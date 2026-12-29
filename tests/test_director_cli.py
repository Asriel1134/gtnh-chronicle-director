import copy
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
import uuid
import zipfile

TOOLS = Path(__file__).resolve().parents[1] / "tools"
sys.path.insert(0, str(TOOLS))
import director

RENDER = {"width":1920,"height":1080,"fps":60,"mbps":16}
SAMPLE = {"replay":"测试 01.mcpr","preset":"01-Intro","render":RENDER}
FRAMES = [{"t":0,"replayMs":1000,"position":[0,65,0],"rotation":[0,0,0]},
          {"t":3000,"replayMs":4000,"position":[1,65,1],"rotation":[10,10,0]}]


class DirectorTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.instance=Path(self.temp.name)/"游戏 实例"
        self.recordings=self.instance/"replay_recordings"
        self.recordings.mkdir(parents=True)
        self.recording=self.recordings/SAMPLE["replay"]
        with zipfile.ZipFile(self.recording,"w") as z:
            timeline=[
                {"keyframes":[{"time":f["t"],"properties":{"timestamp":f["replayMs"]}} for f in FRAMES],
                 "segments":[0],"interpolators":[{"type":"linear","properties":["timestamp"]}]},
                {"keyframes":[{"time":f["t"],"properties":{"camera:position":f["position"],"camera:rotation":f["rotation"]}} for f in FRAMES],
                 "segments":[0],"interpolators":[{"type":"linear","properties":["camera:position","camera:rotation"]}]}]
            z.writestr("timelines.json", json.dumps({"01-Intro":timeline,"02-Second":timeline}))
            z.writestr("metaData.json",json.dumps({"duration":10000}))
            z.writestr("recording.tmcpr",b"dummy-packet") 
        self.original=self.recording.read_bytes()
        self.q=director.Queue(self.instance)

    def tearDown(self):
        self.assertEqual(self.recording.read_bytes(),self.original)
        self.temp.cleanup()

    def cli(self,*args,ok=True):
        proc=subprocess.run([sys.executable,str(TOOLS/"director.py"),"--instance",str(self.instance),*args],
                            capture_output=True,encoding="utf-8",timeout=8)
        if ok:
            self.assertEqual(proc.returncode,0,proc.stderr)
            return json.loads(proc.stdout)
        self.assertNotEqual(proc.returncode,0)
        return proc

    def test_submit_preview_pause_retry_cancel_status(self):
        self.assertFalse(self.q.armed())
        self.assertEqual(self.cli("replays"),[SAMPLE["replay"]])
        self.assertEqual(self.cli("presets",SAMPLE["replay"]),["01-Intro","02-Second"])
        response=self.cli("preview","--replay",SAMPLE["replay"],"--preset","01-Intro")
        identifier=response["ids"][0]
        self.assertFalse(response["armed"])
        self.assertEqual(self.q.request(identifier)["render"],{"width":852,"height":480,"fps":30,"mbps":3})
        self.assertEqual(self.cli("status",identifier)["state"],"queued")
        self.assertTrue(self.cli("arm")["armed"])
        self.assertFalse(self.cli("pause")["armed"])
        self.assertTrue(self.cli("cancel",identifier)["cancelRequested"])
        self.assertEqual(self.q.path("cancel",identifier).read_bytes(),b"")
        director.publish(self.q.path("status",identifier),director.json_bytes({"id":identifier,"state":"cancelled","updatedMs":1,"message":"已取消"}))
        self.assertEqual(self.cli("wait",identifier,ok=False).returncode,3)
        new=self.cli("retry",identifier)["ids"][0]
        self.assertNotEqual(new,identifier)
        self.assertEqual(self.q.request(new)["preset"],"01-Intro")
        self.assertEqual(len(self.cli("list")),2)
        self.assertEqual(self.cli("output",identifier,ok=False).returncode,2)

    def test_batch_order_and_validation_all_first(self):
        wrong={**SAMPLE,"preset":"absent"}
        with self.assertRaises(director.DirectorError):
            self.q.submit([SAMPLE,wrong])
        self.assertEqual(self.q.ids(),[])
        ids=self.q.submit([SAMPLE,{**SAMPLE,"preset":"02-Second"},SAMPLE])
        stamps=[self.q.path("pending",i).stat().st_mtime_ns for i in ids]
        self.assertEqual(stamps,sorted(set(stamps)))
        n=self.q.submit([SAMPLE])[0]
        self.assertGreater(self.q.path("pending",n).stat().st_mtime_ns,stamps[-1])
        self.assertFalse(self.q.armed())

    def test_schema_boundaries(self):
        base={"replay":SAMPLE["replay"],"keyframes":FRAMES,"render":RENDER}
        self.assertEqual(director.validate_spec(base)["keyframes"],FRAMES)
        bad=[{"replay":"../bad.mcpr"},{"preset":"x"},{"unknown":123},{"id":"x"},{"schema":True}]
        for override in bad:
            with self.subTest(override=override),self.assertRaises(director.DirectorError):
                director.validate_spec({**base,**override})
        for change in ({"t":0},{"t":1},{"replayMs":0},{"position":[0,4097,0]},{"rotation":[0,91,0]},
                       {"position":[0,float("nan"),0]},{"position":[0,10**1000,0]},{"rotation":[True,0,0]}):
            spec=copy.deepcopy(base)
            spec["keyframes"][1].update(change)
            with self.subTest(change=str(change)[:80]),self.assertRaises(director.DirectorError):
                director.validate_spec(spec)
        for field,value in (("fps",40),("width",321),("mbps",False),("height",0)):
            spec=copy.deepcopy(base);spec["render"][field]=value
            with self.assertRaises(director.DirectorError):
                director.validate_spec(spec)

    def test_invalid_json(self):
        for invalid in (b'{"a":1,"a":2}',b'{"a":NaN}',b'{"a":Infinity}',b'{{',b'\xff'):
            with self.subTest(invalid=invalid),self.assertRaises(director.DirectorError):
                director.decode(invalid)

    def test_no_escape_or_overwrite(self):
        for name in ("../Test.mcpr","a/b.mcpr","a\\b.mcpr","C:bad.mcpr","NUL.mcpr","CONIN$.mcpr","COM².mcpr","LPT³.mcpr","~test.mcpr",".test.mcpr","test.mcpr.mcpr","bad.mcpr.","bad.mcpr ","\\server\\x.mcpr","test.mcpr\x00"):
            with self.subTest(name=name),self.assertRaises(director.DirectorError):
                self.q.replay(name)
        try:
            (self.recordings/"link.mcpr").symlink_to(self.recording)
            with self.assertRaises(director.DirectorError):
                self.q.replay("link.mcpr")
        except OSError:
            pass
        identifier=self.q.submit([SAMPLE])[0]
        with self.assertRaises(director.DirectorError):
            self.q.submit([{**SAMPLE,"id":identifier}])
        self.assertTrue(self.q.path("pending",identifier).is_file())
        self.assertEqual(len(list(self.q.dirs["pending"].iterdir())),1)
        self.assertEqual(self.q.request(identifier)["schema"],1)

    def test_actual_output_check(self):
        identifier=self.q.submit([SAMPLE])[0]
        director.publish(self.q.path("status",identifier),director.json_bytes({"id":identifier,"state":"succeeded","updatedMs":1,"message":"完成","output":"arbitrary/path"}))
        self.assertEqual(self.cli("output",identifier,ok=False).returncode,2)
        path=self.q.output(identifier)
        path.parent.mkdir(parents=True)
        path.write_bytes(b"test-output") # Test contract only, not MC rendering.
        self.assertEqual(self.cli("output",identifier,ok=False).returncode,2)
        director.publish(self.q.path("status",identifier),director.json_bytes({"id":identifier,"state":"succeeded",
            "updatedMs":2,"message":"完成","output":path.relative_to(self.instance).as_posix()}),replace=True)
        self.assertEqual(self.cli("output",identifier)["path"],str(path))

    def test_explicit_keyframes_cli_and_json_playlist(self):
        frames=self.instance/"keyframes.json"
        frames.write_bytes(director.json_bytes(FRAMES))
        response=self.cli("submit","--replay",SAMPLE["replay"],"--keyframes",str(frames),"--width","1280","--height","720")
        self.assertEqual(self.q.request(response["ids"][0])["keyframes"],FRAMES)
        playlist=self.instance/"playlist.json"
        playlist.write_bytes(director.json_bytes({"shots":[SAMPLE,SAMPLE]}))
        self.assertEqual(len(self.cli("batch",str(playlist),"--preview")["ids"]),2)

    def test_interpolation_and_heartbeat(self):
        base={"replay":SAMPLE["replay"],"keyframes":copy.deepcopy(FRAMES),"render":RENDER}
        for frame in ({"t":4000,"replayMs":5000,"position":[2,65,2],"rotation":[20,0,0]},
                      {"t":5000,"replayMs":6000,"position":[4,65,3],"rotation":[30,0,0]}):
            base["keyframes"].append(frame)
        for mode in ("linear","cubic-spline","catmull-rom-spline"):
            self.assertTrue(self.q.submit([{**base,"interpolation":mode}]))
        with self.assertRaises(director.DirectorError):
            self.q.submit([{**SAMPLE,"interpolation":"linear"}])
        base["keyframes"][1]["position"]=base["keyframes"][0]["position"]
        with self.assertRaises(director.DirectorError):
            self.q.submit([{**base,"interpolation":"cubic-spline"}])
        self.assertEqual(self.q.heartbeat()["state"],"not_seen")
        heartbeat={"schema":1,"state":"waiting_menu","updatedMs":int(time.time()*1000),"compatible":True,"version":"1.0.0","message":""}
        director.publish(self.q.root/"client.json",director.json_bytes(heartbeat))
        self.assertFalse(self.cli("diagnose")["client"]["stale"])
        heartbeat["updatedMs"]-=60000
        director.publish(self.q.root/"client.json",director.json_bytes(heartbeat),replace=True)
        self.assertTrue(self.q.heartbeat()["stale"])

    def test_fork_preset_interpolation_fixed_metadata(self):
        _,preset=self.q.archive_info(SAMPLE["replay"],True)
        timeline=preset["01-Intro"]
        timeline[1]["keyframes"][0]["properties"]["interpolationFixed"]=None
        timeline[1]["interpolators"][0]["properties"].append("interpolationFixed")
        director.validate_timeline(timeline,10000,60)
        timeline[1]["keyframes"][0]["properties"]["interpolationFixed"]=True
        with self.assertRaises(director.DirectorError):
            director.validate_timeline(timeline,10000,60)

    def test_preview_explicit_id_distinct_and_malformed_cli(self):
        identifier=str(uuid.uuid4())
        spec={**SAMPLE,"id":identifier}
        preview=self.q.submit([spec],True)
        self.assertNotEqual(preview,[identifier])
        self.assertEqual(self.q.submit([spec]),[identifier])
        path=self.instance/"malformed.json"
        path.write_bytes(director.json_bytes({"replay":SAMPLE["replay"],"keyframes":[],"render":{}}))
        result=self.cli("submit","--job",str(path),ok=False)
        self.assertNotIn("Traceback",result.stderr)

    def test_false_success_never_reported_from_missing_status(self):
        identifier=self.q.submit([SAMPLE])[0]
        result=self.cli("wait",identifier,"--timeout","0.01",ok=False)
        self.assertEqual(result.returncode,2)
        self.assertEqual(self.q.status(identifier)["state"],"queued")


if __name__=="__main__":
    unittest.main()
