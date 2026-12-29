import json
import math
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"tools"))
import shots
import director
import canary


def event(seq, ms, kind="route_sample", *, name="Test.mcpr", dim=0, x=1, y=64, z=2, data=None, session="mock"):
    return {"v":2,"session":session,"seq":seq,"type":kind,
            "utc_ms":100000+ms,"session_ms":ms,"position":{"dim":dim,"x":x,"y":y,"z":z,"yaw":90,"pitch":0},
            "replay":{"recording":True,"method":"replaymod_last_packet","replay_ms":ms,
                      "replay_file":name,"recording_start_epoch_ms":100000},"data":data or {}}


class Planning(unittest.TestCase):
    def setUp(self):
        self.archives={"Test.mcpr":{"replay":"Test.mcpr","epoch":100000,"duration":100000}}
        self.events=[event(1,8000),event(2,10000,"bookmark"),event(3,14000)]

    def test_plan(self):
        playlist, report = shots.plan(self.events,self.archives,limit=1,variants=3)
        self.assertEqual(len(playlist["shots"]),3)
        self.assertEqual(report["shots"][0]["seq"],2)
        self.assertEqual(report["shots"][0]["review"],"needs_real_replay_preview")
        for s in playlist["shots"]:
            self.assertEqual(s["schema"],1)
            self.assertEqual(s["keyframes"][0]["t"],0)
            self.assertEqual(s["keyframes"][0]["replayMs"],8000)
            self.assertEqual(s["keyframes"][-1]["replayMs"],13000)
            self.assertEqual(s["render"],shots.PREF)
            validated = director.validate_spec(s,preview=True)
            self.assertEqual(validated["keyframes"],s["keyframes"])

    def test_follow_orbit_overhead_and_timelapse(self):
        route=[event(i,1000*i,"route_sample",x=i*1.2) for i in range(1,8)]
        p,r=shots.plan(route,self.archives,selections=[4],style="follow",variants=3)
        self.assertGreaterEqual(r["shots"][0]["routeSamples"],3)
        for shot in p["shots"]:
            director.validate_spec(shot)
            self.assertEqual(shot["keyframes"][0]["t"],0)
            self.assertGreater(shot["keyframes"][-1]["position"][0],shot["keyframes"][0]["position"][0])
        with self.assertRaises(shots.PlanningError):
            shots.plan(self.events,self.archives,selections=[2],style="follow")
        for style in ("orbit","overhead"):
            p,_=shots.plan(self.events,self.archives,selections=[2],style=style)
            director.validate_spec(p["shots"][0])
        p,r=shots.plan(self.events,self.archives,selections=[2],style="timelapse",speed=4)
        final=p["shots"][0]["keyframes"][-1]
        self.assertEqual(final["t"],1250)
        self.assertEqual(final["replayMs"],13000)
        self.assertEqual(r["shots"][0]["anchorFilmMs"],500)
        director.validate_spec(p["shots"][0])

    def test_exact_match_only(self):
        e=self.events[1]
        for key,value in (("recording",False),("replay_file","Renamed.mcpr"),("recording_start_epoch_ms",99999),("method","unlinked"),("replay_ms",100001)):
            changed=dict(e,replay=dict(e["replay"],**{key:value}))
            self.assertIsNone(shots.event_anchor(changed,self.archives))
        arbitrary=dict(e,replay={},utc_ms=100010)
        self.assertIsNone(shots.event_anchor(arbitrary,self.archives))

    def test_dimension_and_teleport_break(self):
        es=[event(1,1000),event(2,2000,"bookmark"),event(3,2100,"movement_discontinuity_observed"),
            event(4,2200,dim=2),event(5,3000,"bookmark",dim=2)]
        p,r=shots.plan(es,self.archives,limit=2)
        byseq={row["seq"]:row["windowMs"] for row in r["shots"]}
        self.assertEqual(byseq[2],[1000,2000])
        self.assertEqual(byseq[5],[2200,3000])

    def test_sparse_teleport(self):
        es=[event(1,1000),event(2,2000,"bookmark",x=800)]
        with self.assertRaises(shots.PlanningError):
            shots.plan(es,self.archives)

    def test_manual(self):
        e=dict(self.events[1],replay={})
        fields={"session":"mock","seq":2,"replay":"Test.mcpr","replayMs":9000,"startMs":8000,"endMs":10000,"verified":True}
        with tempfile.TemporaryDirectory() as td:
            p=Path(td)/"manual.json"
            p.write_text(json.dumps([fields]))
            m=shots.manual_anchors(p,self.archives)
            q,r=shots.plan([e],self.archives,m,selections=[2])
            self.assertEqual(r["shots"][0]["anchorMethod"],"manually_verified_window")
            self.assertEqual(r["shots"][0]["windowMs"],[8000,10000])
            p.write_text(json.dumps([dict(fields,verified=False)]))
            with self.assertRaises(shots.PlanningError): shots.manual_anchors(p,self.archives)

    def test_targets_and_yaw(self):
        e=event(1,1000,"block_placement_observed",data={"block_dim":0,"block_x":2,"block_y":64,"block_z":2})
        p=shots.pose(e)
        target,source=shots.block_target(e,p)
        self.assertEqual(source,"observed_block")
        self.assertEqual(target,(2.5,64.5,2.5))
        e["data"]["block_dim"]=1
        self.assertEqual(shots.block_target(e,p)[1],"observer_upper_body")
        # Minecraft yaw=0 looks +Z, yaw=-90 looks +X; pitch positive down.
        self.assertEqual(shots.look_at([0,0,0],[0,0,1]),[0,0,0])
        self.assertEqual(shots.look_at([0,0,0],[1,0,0]),[-90,0,0])
        self.assertEqual(shots.look_at([0,1,0],[0,0,1]),[0,45,0])
        r=shots.look_at([0,0,0],[0.01,0,-1],179)
        self.assertLess(abs(r[0]-179),2)

    def test_archive_closure_and_safe_paths(self):
        with tempfile.TemporaryDirectory() as td:
            d=Path(td)
            with zipfile.ZipFile(d/"Test.mcpr","w") as z:
                z.writestr("metaData.json",json.dumps({"date":100000,"duration":100000,"serverName":"PRIVATE"}))
                z.writestr("recording.tmcpr",b"testdummy")
            with zipfile.ZipFile(d/"MetadataOnly.mcpr","w") as z:
                z.writestr("metaData.json",json.dumps({"date":100000,"duration":100000}))
            (d/"recording").mkdir()
            shutil.copy(d/"Test.mcpr",d/"recording"/"Open.mcpr")
            (d/"Link.mcpr").symlink_to(d/"Test.mcpr")
            a,b=shots.scan_archives(d)
            self.assertEqual(list(a),["Test.mcpr"])
            self.assertEqual(set(b),{"MetadataOnly.mcpr","Link.mcpr"})
            self.assertNotIn("PRIVATE",json.dumps(a))
            for bad in ("../Test.mcpr","http://bad.mcpr","foo:Test.mcpr","foo\\Test.mcpr"):
                with self.assertRaises(shots.PlanningError): shots.safe_child(d,bad,".mcpr")

    def test_cli_and_promotion(self):
        with tempfile.TemporaryDirectory() as td:
            d=Path(td)
            with zipfile.ZipFile(d/"Test.mcpr","w") as z:
                z.writestr("metaData.json",json.dumps({"date":100000,"duration":100000}))
                z.writestr("recording.tmcpr",b"testdummy")
            ev=d/"events.jsonl"
            ev.write_text("".join(json.dumps(e)+"\n" for e in self.events)+"{partial")
            out=d/"preview.json"
            self.assertEqual(shots.main(["plan",str(ev),str(d),str(out),"--limit","1","--variants","2"]),0)
            original=json.loads(out.read_bytes())["shots"]
            final=d/"final.json"
            self.assertEqual(shots.main(["promote",str(out),str(final),"--label",original[1]["label"]]),0)
            result=json.loads(final.read_bytes())["shots"]
            self.assertEqual(result[0]["keyframes"],original[1]["keyframes"])
            self.assertEqual(result[0]["render"],{"width":1920,"height":1080,"fps":60,"mbps":20})
            self.assertEqual(shots.main(["plan",str(ev),str(d),str(out)]),2)
            edited=dict(original[0],interpolation="catmull-rom-spline")
            # Smooth paths require four distinct positions; retain exact edited path on promotion.
            k=edited["keyframes"]
            extra=dict(k[1],t=(k[0]["t"]+k[1]["t"])//2,replayMs=(k[0]["replayMs"]+k[1]["replayMs"])//2,
                       position=[(a+b)/2 for a,b in zip(k[0]["position"],k[1]["position"])])
            edited["keyframes"]=[k[0],extra,k[1],k[2]]
            sample=d/"curved.json";sample.write_text(json.dumps({"shots":[edited]}))
            curved=shots.promote(sample,[edited["label"]],width=1920,height=1080,fps=60,mbps=16)
            self.assertEqual(curved["shots"][0]["interpolation"],"catmull-rom-spline")
            self.assertEqual(curved["shots"][0]["keyframes"],edited["keyframes"])

    def test_duplicate_event(self):
        with tempfile.TemporaryDirectory() as td:
            f=Path(td)/"events.jsonl"
            f.write_text((json.dumps(self.events[0])+"\n")*2)
            with self.assertRaises(shots.PlanningError): shots.read_events(f)



class CanaryBoundaries(unittest.TestCase):
    def test_no_arm_no_queue_mutation(self):
        class Unreachable:
            def __getattr__(self,k):
                raise AssertionError("must not touch queue")
        with self.assertRaises(shots.PlanningError):
            canary.canary(Unreachable(),"x.mcpr","p",Path("output"),"ffmpeg","ffprobe",5,arm=False)

    def test_timeout_only_cancels_own_task(self):
        # A mock queue tests cancellation only; does not model a real renderer.
        class QueueFixture:
            def __init__(self,src):
                self.src=src; self.enabled=False; self.cancelled=[]; self.paused=0
                self.submitted=False
            def heartbeat(self): return {"stale":False,"compatible":True,"state":"paused"}
            def armed(self): return self.enabled
            def listing(self): return [{"id":"only","state":"queued"}] if self.submitted else []
            def archive_info(self,*a,**kw):
                paths=[]
                for properties in (({"timestamp":1000},{"timestamp":2000}),
                    ({"camera:position":[0,65,0],"camera:rotation":[0,0,0]},
                     {"camera:position":[1,65,0],"camera:rotation":[0,0,0]})):
                    paths.append({"keyframes":[{"time":0,"properties":properties[0]},
                                               {"time":1000,"properties":properties[1]}],
                                  "segments":[0],"interpolators":[{"type":"linear","properties":list(properties[0])}]})
                return 5000,{"p":paths}
            def replay(self,n): return self.src
            def submit(self,shots,preview):
                self.submitted=True
                return ["only"]
            def arm(self): self.enabled=True
            def pause(self): self.enabled=False;self.paused+=1
            def wait(self,*a,**kw): raise director.DirectorError("等待超时")
            def status(self,id): return {"id":id,"state":"queued"}
            def cancel(self,id): self.cancelled.append(id)
        with tempfile.TemporaryDirectory() as td:
            d=Path(td); src=d/"fake.mcpr";src.write_bytes(b"mock fixture")
            q=QueueFixture(src)
            with self.assertRaises(director.DirectorError):
                canary.canary(q,"fake.mcpr","p",d/"report","ffmpeg","ffprobe",5,arm=True)
            self.assertEqual(q.cancelled,["only"])
            self.assertFalse(q.armed())
            self.assertEqual(q.paused,1)
            self.assertEqual(src.read_bytes(),b"mock fixture")
            self.assertFalse((d/"report").exists())

@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"),"requires FFmpeg")
class Media(unittest.TestCase):
    def test_mixed_fps_frame_accurate_assembly(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td)
            for name,color,duration,fps in (("a.mp4","red",".44",25),("b.mp4","blue",".733333",30)):
                subprocess.run(["ffmpeg","-hide_banner","-loglevel","error","-f","lavfi",
                    "-i",f"color=c={color}:s=320x180:d={float(duration)}:r={fps}","-c:v","libx264","-pix_fmt","yuv420p","-threads","1",str(root/name)],check=True)
            a,b=[shots.video_probe(shots.executable("ffprobe"),root/n) for n in ("a.mp4","b.mp4")]
            captions=root/"captions.json"
            captions.write_text(json.dumps([{"clip":1,"startMs":0,"endMs":350,"text":"第一段"},
                                           {"clip":2,"startMs":0,"endMs":650,"text":"第二段"}],ensure_ascii=False),encoding="utf-8")
            meta=shots.assemble(shots.executable("ffmpeg"),shots.executable("ffprobe"),root,
                ["a.mp4","b.mp4"],root/"mixed.mp4",width=320,height=180,fps=60,subtitles=captions,srt_out=root/"mixed.srt")
            frames=round(a["duration"]*60)+round(b["duration"]*60)
            self.assertEqual(int(meta["nb_frames"]),frames)
            self.assertAlmostEqual(meta["duration"],frames/60,places=5)
            expected=shots.srt_time(round(round(a["duration"]*60)*1000/60))
            self.assertIn(expected+" -->",(root/"mixed.srt").read_text(encoding="utf-8"))

    def test_real_ffmpeg_entrypoint(self):
        # Functional media fixtures only: not a claim of a ReplayMod render.
        with tempfile.TemporaryDirectory() as td:
            root=Path(td)
            for name,color in (("one.mp4","red"),("two.mp4","blue")):
                subprocess.run(["ffmpeg","-hide_banner","-loglevel","error","-f","lavfi",
                    "-i",f"color=c={color}:s=320x180:d=0.5:r=24","-c:v","libx264","-pix_fmt","yuv420p","-threads","1",str(root/name)],check=True)
            sheet=root/"sheet"
            self.assertEqual(shots.main(["sheet",str(root),str(sheet),"one.mp4","two.mp4","--frames","2"]),0)
            self.assertEqual(len(list(sheet.glob("*.png"))),4)
            self.assertIn("one.mp4",(sheet/"index.html").read_text())
            output=root/"final.mp4"
            self.assertEqual(shots.main(["assemble",str(root),str(output),"one.mp4","two.mp4","--width","320","--height","180","--fps","24"]),0)
            meta=shots.video_probe(shots.executable("ffprobe"),output)
            self.assertAlmostEqual(meta["duration"],1.0,places=1)
            self.assertEqual(meta["width"],320)
            self.assertEqual(shots.main(["assemble",str(root),str(output),"one.mp4"]),2)
            # Genuine UTF-8 caption track and fade-to-black transition.
            captions=root/"captions.json"
            captions.write_text(json.dumps([{"clip":1,"startMs":0,"endMs":400,"text":"蒸汽时代"},
                                            {"clip":2,"startMs":20,"endMs":470,"text":"工业发展"}],ensure_ascii=False),encoding="utf-8")
            captioned=root/"captioned.mp4"
            sidecar=root/"captioned.srt"
            self.assertEqual(shots.main(["assemble",str(root),str(captioned),"one.mp4","two.mp4",
                                          "--width","320","--height","180","--fps","24",
                                          "--transition","fade","--fade-seconds","0.2",
                                          "--subtitles",str(captions),"--srt-out",str(sidecar)]),0)
            self.assertIn("00:00:00,520",sidecar.read_text(encoding="utf-8"))
            extracted=subprocess.run(["ffmpeg","-hide_banner","-loglevel","error","-i",str(captioned),
                                       "-map","0:s:0","-f","srt","-"],check=True,capture_output=True).stdout.decode("utf-8")
            self.assertIn("蒸汽时代",extracted)
            self.assertIn("工业发展",extracted)
            # Actual decoded transition is nearly black at the second clip's first frame.
            pix=subprocess.run(["ffmpeg","-hide_banner","-loglevel","error","-ss","0.5","-i",str(captioned),
                                "-frames:v","1","-vf","scale=1:1","-pix_fmt","rgb24","-f","rawvideo","-"],
                                check=True,capture_output=True).stdout
            self.assertEqual(len(pix),3)
            self.assertLess(max(pix),40)
            # Auto event captions map through clip-relative rendered time and physical concatenation.
            review=root/"review.json"
            review.write_text(json.dumps({"shots":[{"label":"A","seq":4,"eventType":"bookmark","anchorFilmMs":200,"windowMs":[0,500],"speed":1},
                                                  {"label":"B","seq":5,"eventType":"ore_discovery_observed","anchorFilmMs":100,"windowMs":[1000,1500],"speed":1}]}))
            meta=shots.assemble(shots.executable("ffmpeg"),shots.executable("ffprobe"),root,
                        ["one.mp4","two.mp4"],root/"auto.mp4",width=320,height=180,fps=24,review=review,labels=["A","B"])
            self.assertEqual(meta["subtitleCues"],2)
            frames=canary.extract_true_frames(shots.executable("ffmpeg"),output,24,root/"canary-frames")
            self.assertEqual([f["frame"] for f in frames],[0,12,23])
            self.assertEqual(len(list((root/"canary-frames").glob("*.png"))),3)


if __name__=="__main__":
    unittest.main()
