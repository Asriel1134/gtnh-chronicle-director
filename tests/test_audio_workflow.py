"""True FFmpeg/ffprobe integration against local diagnostic pulses, not a Minecraft render."""
from array import array
import json
import shutil
import subprocess
import sys
import tempfile
import unittest
import wave
import zipfile
from pathlib import Path

TOOLS=Path(__file__).resolve().parents[1]/"tools"
sys.path.insert(0,str(TOOLS))
import director as d
import shots
import canary
import batch_workflow as b


class AudioFlow(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name)
        self.world=self.root/"测试 实例"
        rec=self.world/"replay_recordings"
        rec.mkdir(parents=True)
        with zipfile.ZipFile(rec/"录.mcpr","w") as z:
            z.writestr("metaData.json",'{"duration":3000}')
            z.writestr("recording.tmcpr",b"fixture_only_not_a_game")
        self.q=d.Queue(self.world)
        self.spec={"label":"动作","replay":"录.mcpr","keyframes":[
            {"t":0,"replayMs":1000,"position":[1,64,0],"rotation":[0,0,0]},
            {"t":1000,"replayMs":2000,"position":[2,64,0],"rotation":[0,0,0]}],
            "render":{"width":320,"height":180,"fps":24,"mbps":4,"audio":"game"}}
        self.plan=self.root/"shots.json"
        self.receipt=self.root/"final.json"

    def cli(self,name,*args,ok=True):
        p=subprocess.run([sys.executable,str(TOOLS/name),*map(str,args)],capture_output=True,text=True,encoding="utf-8",timeout=90)
        self.assertEqual(p.returncode,0 if ok else 2,p.stdout+p.stderr)
        return p.stdout

    def test_jobs_preview_promote_retry_cancel(self):
        for val in [False,None,"wav","AUTO",{},[]]:
            with self.subTest(val=val),self.assertRaises(d.DirectorError):
                d.validate_spec({**self.spec,"render":{**self.spec["render"],"audio":val}})
        job=self.root/"job.json";job.write_bytes(d.json_bytes(self.spec))
        def submit(*arg):
            return json.loads(self.cli("director.py","--instance",self.world,*arg))["ids"][0]
        a=submit("preview","--job",job)
        self.assertEqual(self.q.request(a)["render"]["audio"],"game")
        self.cli("director.py","--instance",self.world,"cancel",a)
        self.assertTrue(self.q.path("cancel",a).exists())
        d.publish(self.q.path("status",a),d.json_bytes({"id":a,"state":"cancelled","message":"fixture","updatedMs":1}))
        a2=submit("retry",a,"--preview")
        self.assertNotEqual(a,a2); self.assertEqual(self.q.request(a2)["render"]["audio"],"game")
        self.assertEqual(self.q.request(submit("submit","--job",job,"--audio","off"))["render"]["audio"],"off")
        self.plan.write_bytes(d.json_bytes({"shots":[self.spec]}))
        for mode in (None,"game","off"):
            out=self.root/(str(mode)+".json")
            self.cli("shots.py","promote",self.plan,out,"--label","动作",*(["--audio",mode] if mode else []))
            self.assertEqual(d.load_json(out)["shots"][0]["render"]["audio"],mode or "game")

    def test_gui_preset_submits_real_queue_payload(self):
        try:import director_gui as gui
        except ImportError:self.skipTest("Tk unavailable")
        from unittest.mock import Mock
        fake=Mock()
        fake.require_queue.return_value=self.q
        fake.replay.get.return_value="录.mcpr";fake.preset.get.return_value="测试"
        fake.settings={k:Mock(**{"get.return_value":str(v)}) for k,v in self.spec["render"].items() if k!="audio"}
        fake.label.get.return_value="动作";fake.game_audio.get.return_value=True
        fake.run.side_effect=lambda f,cb: f()
        self.add_preset()
        gui.Console.submit_preset(fake,True)
        row=self.q.request(self.q.ids()[0]);self.assertEqual(row["render"]["audio"],"game")
        self.assertEqual(row["preset"],"测试")

    def add_preset(self):
        with zipfile.ZipFile(self.q.replay("录.mcpr"),"a") as z:
            frames=self.spec["keyframes"]
            track=lambda op,ks:{"keyframes":[{"time":f["t"],"properties":op(f)} for f in frames],
                "segments":[0],"interpolators":[{"type":"linear","properties":ks}]}
            ts=track(lambda f:{"timestamp":f["replayMs"]},["timestamp"])
            cam=track(lambda f:{"camera:position":f["position"],"camera:rotation":f["rotation"]},["camera:position","camera:rotation"])
            z.writestr("timelines.json",json.dumps({"测试":[ts,cam]}))

    def stage(self,row,color,sound):
        mode=row["render"]["audio"];path=self.q.output(row["id"],audio_mode=mode)
        path.parent.mkdir(exist_ok=True,parents=True)
        width,height,fps=(row["render"][k] for k in ("width","height","fps"))
        command=["ffmpeg","-nostdin","-v","error","-threads","1","-f","lavfi","-i",f"color=c={color}:s={width}x{height}:r={fps}:d=1"]
        state={"id":row["id"],"state":"succeeded","updatedMs":1,"message":"diagnostic fixture",
               "output":path.relative_to(self.world).as_posix()}
        if mode=="game":
            wav=path.parent/"game.wav"
            samples=array("h",[0])*96000
            if sound:
                # A short nonmusical diagnostic pulse centered at 0.25s in LEFT channel only.
                for i in range(12000,12256): samples[2*i]=12000 if i%2==0 else 0
            if sys.byteorder!="little":samples.byteswap()
            with wave.open(str(wav),"wb") as f:
                f.setparams((2,2,48000,48000,"NONE","not compressed"));f.writeframes(samples.tobytes())
            command+=["-i",str(wav),"-map","0:v","-map","1:a","-c:a","aac","-b:a","192k"]
            state["audio"]={"codec":"aac","sampleRate":48000,"channels":2,"sampleFrames":48000,"wavBytes":wav.stat().st_size,"silent":not sound}
            state["audioOutput"]=wav.relative_to(self.world).as_posix()
        command+=["-c:v","libx264","-pix_fmt","yuv420p","-threads","1",str(path)]
        subprocess.run(command,check=True,timeout=30)
        state["video"]={"bytes":path.stat().st_size,"durationSeconds":1.0,"frames":fps,"fps":fps,"width":width,"height":height}
        d.publish(self.q.path("status",row["id"]),d.json_bytes(state))
        return path

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"),"requires FFmpeg")
    def test_canary_entrypoint_and_real_decoded_audio_with_fixture_queue(self):
        # Stub only the game producer; actual filesystem queue, parser, media, SHA, ffprobe, PNG, WAV,
        # AAC decoding and report use the normal entrypoint. Not a graphical-client acceptance claim.
        from unittest.mock import patch
        import time
        self.add_preset()
        original=self.q.replay("录.mcpr").read_bytes()
        d.publish(d.child(self.q.root,"client.json"),d.json_bytes({"schema":1,"state":"paused","compatible":True,
                                                                     "updatedMs":time.time_ns()//1000000}))
        def produce(queue,job,timeout,callback):
            self.stage(queue.request(job),"purple",True)
            return queue.status(job)
        output=self.root/"首次试听"
        with patch.object(d.Queue,"wait",produce):
            self.assertEqual(canary.main(["--instance",str(self.world),"--replay","录.mcpr","--preset","测试",
                "--audio","game","--expect-audible","--report",str(output),"--arm"]),0)
        report=d.load_json(output/"report.json")
        self.assertTrue(report["sound"]["expectAudible"]);self.assertGreater(report["sound"]["peakPcm16"],16)
        self.assertFalse(self.q.armed());self.assertEqual(len(report["frames"]),3)
        self.assertEqual(self.q.replay("录.mcpr").read_bytes(),original)

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"),"requires FFmpeg")
    def test_nested_mixed_batch_native_media_proof_and_audio_order(self):
        modes=[("带声","game","red",True),("无轨","off","green",False),("带声2","game","blue",True),("无事件","game","red",False)]
        self.plan.write_bytes(d.json_bytes({"shots":[{**self.spec,"label":name,"render":{**self.spec["render"],"audio":mode}}
            for name,mode,_,_ in modes]}))
        argv=("--instance",self.world)
        self.cli("batch_workflow.py",*argv,"start",self.plan,self.receipt,"--final")
        record=b.read_receipt(self.receipt,self.q)
        paths=[self.stage(row,c,sound) for row,(_,_,c,sound) in zip(record["shots"],modes)]
        first=record["shots"][0];last=record["shots"][-1]
        report=json.loads(self.cli("director.py",*argv,"output",first["id"]))
        self.assertEqual(report["wav"],str(paths[0].with_name("game.wav")))
        canary.decoded_audio("ffmpeg",paths[0],1,report["audio"],expect_audible=True)
        with self.assertRaises(shots.PlanningError):
            canary.decoded_audio("ffmpeg",paths[-1],1,self.q.status(last["id"])["audio"],expect_audible=True)
        self.assertTrue(canary.decoded_audio("ffmpeg",paths[-1],1,self.q.status(last["id"])["audio"])["silent"])
        captions=self.root/"captions.json"
        captions.write_bytes(d.json_bytes([{"clip":2,"startMs":100,"endMs":750,"text":"测试字幕"}]))
        for transition in ("cut","fade"):
            out=self.root/(transition+".mp4")
            result=json.loads(self.cli("batch_workflow.py",*argv,"assemble",self.receipt,out,"--width",320,
                "--height",180,"--fps",60,"--transition",transition,"--captions",captions))
            self.assertEqual(result["subtitleCues"],1)
            self.assertEqual(result["silentInputClips"],[2])
            self.assertEqual(result["losslessAudioInputs"],[1,3,4])
            self.assertEqual(result["nb_frames"],"240");self.assertEqual(result["audio"]["channels"],2)
            raw=subprocess.check_output(["ffmpeg","-nostdin","-v","error","-i",str(out),"-map","0:a:0","-f","s16le","pipe:1"],timeout=30)
            sig=array("h");sig.frombytes(raw)
            if sys.byteorder!="little":sig.byteswap()
            for sec,present in enumerate((True,False,True,False)):
                left=sig[(sec*48000+11000)*2:(sec*48000+13000)*2:2]
                right=sig[(sec*48000+11000)*2+1:(sec*48000+13000)*2:2]
                self.assertEqual(max(map(abs,left))>200,present)
                self.assertLess(max(map(abs,right)),100)
        paths[0].with_name("game.wav").rename(self.root/"missing.wav")
        self.cli("director.py",*argv,"output",first["id"],ok=False)
        self.cli("batch_workflow.py",*argv,"assemble",self.receipt,self.root/"bad.mp4",ok=False)
        self.assertFalse((self.root/"bad.mp4").exists())


if __name__=="__main__":unittest.main()
