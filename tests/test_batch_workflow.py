from pathlib import Path
import json
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
import zipfile
from unittest.mock import patch

TOOLS=Path(__file__).resolve().parents[1]/"tools"
sys.path.insert(0,str(TOOLS))
import director as d
import batch_workflow as b
import shots


class BatchTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.root=Path(self.temp.name)
        self.instance=self.root/"游戏实例"
        rec=self.instance/"replay_recordings"
        rec.mkdir(parents=True)
        self.source=rec/"示例.mcpr"
        with zipfile.ZipFile(self.source,"w") as z:
            z.writestr("metaData.json",'{"duration":10000}')
            z.writestr("recording.tmcpr","synthetic-test-fixture")
        self.original=self.source.read_bytes()
        self.queue=d.Queue(self.instance)
        self.plan=self.root/"playlist.json"
        self.receipt=self.root/"receipt.json"
        base={"schema":1,"replay":"示例.mcpr","render":{"width":320,"height":180,"fps":24,"mbps":4},
              "keyframes":[{"t":0,"replayMs":1000,"position":[0,65,0],"rotation":[0,0,0]},
                            {"t":1000,"replayMs":2000,"position":[1,65,0],"rotation":[0,0,0]}]}
        self.rows=[{**base,"label":"开场 <甲>"},{**base,"label":"设备 乙"}]
        self.plan.write_bytes(d.json_bytes({"shots":self.rows}))

    def tearDown(self):
        self.assertEqual(self.source.read_bytes(),self.original)
        self.temp.cleanup()

    def cli(self,*args,expected=0):
        proc=subprocess.run([sys.executable,str(TOOLS/"batch_workflow.py"),"--instance",str(self.instance),*map(str,args)],
            encoding="utf-8",capture_output=True,timeout=60)
        self.assertEqual(proc.returncode,expected,proc.stderr)
        return json.loads(proc.stdout) if proc.stdout else None

    def test_receipt_idempotent_and_disabled(self):
        first=self.cli("start",self.plan,self.receipt,"--preview")
        second=self.cli("start",self.plan,self.receipt,"--preview")
        self.assertEqual(first["newlySubmitted"],2);self.assertEqual(second["newlySubmitted"],0)
        self.assertEqual(first["jobs"],second["jobs"])
        self.assertFalse(self.queue.armed())
        state=self.cli("status",self.receipt)
        self.assertEqual([s["label"] for s in state["jobs"]],["开场 <甲>","设备 乙"])
        self.assertTrue(all(s["state"]=="queued" for s in state["jobs"]))
        self.cli("start",self.plan,self.receipt,"--final",expected=2)
        self.plan.write_bytes(d.json_bytes({"shots":self.rows[::-1]}))
        self.cli("start",self.plan,self.receipt,"--preview",expected=2)
        self.assertEqual(len(self.queue.ids()),2)

    def test_receipt_mode_tamper_detected(self):
        self.cli("start",self.plan,self.receipt,"--preview")
        value=json.loads(self.receipt.read_bytes())
        value["mode"]="final"
        self.receipt.write_bytes(d.json_bytes(value))
        self.cli("status",self.receipt,expected=2)
        self.cli("assemble",self.receipt,self.root/"wrong.mp4",expected=2)

    def test_partial_submission_recovery(self):
        submit=self.queue.submit
        def partial(specs,preview=False):
            submit(specs[:1],preview)
            raise OSError("模拟 CLI 中断")
        with patch.object(self.queue,"submit",partial):
            with self.assertRaises(OSError):b.start(self.queue,self.plan,self.receipt,"preview")
        record=b.read_receipt(self.receipt,self.queue)
        self.assertEqual([r["state"] for r in b.status_rows(self.queue,record)],["queued","not_submitted"])
        resumed=b.start(self.queue,self.plan,self.receipt,"preview")
        self.assertEqual(resumed["newlySubmitted"],1)
        self.assertEqual([r["id"] for r in resumed["jobs"]],[s["id"] for s in record["shots"]])
        self.assertEqual(len(self.queue.ids()),2)

    def test_reject_low_quality_final_and_duplicate_labels(self):
        low=[{**s,"render":{"width":640,"height":360,"fps":24,"mbps":3}} for s in self.rows]
        self.plan.write_bytes(d.json_bytes({"shots":low}))
        self.cli("start",self.plan,self.receipt,"--final",expected=2)
        self.assertFalse(self.receipt.exists())
        self.plan.write_bytes(d.json_bytes({"shots":[self.rows[0],self.rows[0]]}))
        self.cli("start",self.plan,self.receipt,"--preview",expected=2)
        self.assertFalse(self.receipt.exists())
        self.assertEqual(self.queue.ids(),[])

    def test_terminal_without_verified_media_fails(self):
        result=self.cli("start",self.plan,self.receipt,"--preview")
        id=result["jobs"][0]["id"]
        d.publish(self.queue.path("status",id),d.json_bytes({"id":id,"state":"succeeded","message":"test","updatedMs":1}))
        state=self.cli("status",self.receipt)
        self.assertEqual(state["jobs"][0]["state"],"unverified")
        self.cli("wait",self.receipt,expected=2)
        self.cli("assemble",self.receipt,self.root/"wrong.mp4",expected=2)
        self.assertFalse((self.root/"wrong.mp4").exists())

    def synthetic_completed(self,record):
        # Test local media functions with known synthetic encoded clips and fixture state;
        # this is deliberately NOT a game/ReplayMod render test.
        for i,spec in enumerate(record["shots"]):
            path=self.queue.output(spec["id"]);path.parent.mkdir(parents=True,exist_ok=True)
            settings=spec["render"]
            subprocess.run(["ffmpeg","-hide_banner","-loglevel","error","-f","lavfi","-i",
                f"color=c={'blue' if i==0 else 'green'}:s={settings['width']}x{settings['height']}:r={settings['fps']}:d=1",
                "-an","-c:v","libx264","-threads","1","-pix_fmt","yuv420p",str(path)],check=True,timeout=20)
            meta=shots.video_probe("ffprobe",path)
            proof={"width":meta["width"],"height":meta["height"],"fps":settings["fps"],"frames":int(meta["nb_frames"]),
                "durationSeconds":meta["duration"],"bytes":path.stat().st_size}
            status={"id":spec["id"],"state":"succeeded","updatedMs":int(time.time()*1000),"message":"synthetic fixture",
                    "output":f"replay_videos/chronicle/{spec['id']}.mp4","video":proof}
            d.publish(self.queue.path("status",spec["id"]),d.json_bytes(status))

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"),"requires ffmpeg and ffprobe")
    def test_preview_sheet_and_final_assembly_with_chinese_caption(self):
        self.cli("start",self.plan,self.receipt,"--preview")
        record=b.read_receipt(self.receipt,self.queue)
        self.synthetic_completed(record)
        self.assertEqual(self.cli("wait",self.receipt)["jobs"][0]["state"],"succeeded")
        result=self.cli("sheet",self.receipt,self.root/"sheet","--frames",1)
        index=Path(result["page"]).read_text("utf-8")
        self.assertLess(index.index("开场 &lt;甲&gt;"),index.index("设备 乙"))
        self.assertEqual(len(list((self.root/"sheet").glob("*.png"))),2)
        self.cli("assemble",self.receipt,self.root/"wrong.mp4",expected=2)
        final=self.root/"final.json"
        self.cli("start",self.plan,final,"--final")
        final_record=b.read_receipt(final,self.queue)
        self.assertTrue(set(s["id"] for s in record["shots"]).isdisjoint(s["id"] for s in final_record["shots"]))
        self.cli("assemble",final,self.root/"unready.mp4",expected=2)
        self.synthetic_completed(final_record)
        self.cli("sheet",final,self.root/"wrong-sheet",expected=2)
        captions=self.root/"cn.json"
        captions.write_bytes(d.json_bytes([{"clip":1,"startMs":100,"endMs":800,"text":"开场 · 中文字幕"},
                                         {"clip":2,"startMs":100,"endMs":800,"text":"设备细节"}]))
        result=self.cli("assemble",final,self.root/"成片.mp4","--width",320,"--height",180,"--fps",24,
                        "--transition","fade","--captions",captions,"--srt-out",self.root/"captions.srt")
        self.assertEqual(result["subtitleCues"],2)
        self.assertEqual(result["transition"],"fade")
        self.assertAlmostEqual(result["duration"],2,places=1)
        self.assertIn("中文字幕",(self.root/"captions.srt").read_text("utf-8"))
        self.assertEqual(result["labels"],["开场 <甲>","设备 乙"])
        evidence=self.root/"review.json"
        evidence.write_bytes(d.json_bytes({"shots":[
            {"label":r["label"],"seq":i+1,"eventType":"block_placement_observed","replay":r["replay"],
             "windowMs":[1000,2000],"speed":1,"anchorFilmMs":500} for i,r in enumerate(self.rows)
        ]}))
        result=self.cli("assemble",final,self.root/"selected.mp4","--width",320,"--height",180,"--fps",24,
                        "--review",evidence,"--label","设备 乙","--label","开场 <甲>")
        self.assertEqual(result["labels"],["设备 乙","开场 <甲>"])
        self.assertEqual(result["subtitleCues"],2)
        clip=self.queue.output(final_record["shots"][0]["id"])
        with clip.open("ab") as f:f.write(b"changed")
        self.cli("assemble",final,self.root/"tampered.mp4",expected=2)


if __name__=="__main__":unittest.main()
