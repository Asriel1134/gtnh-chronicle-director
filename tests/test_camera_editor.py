import copy, json, math, subprocess, sys, tempfile, unittest
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT/'tools'))
from camera_editor import project,refine,frame_stats,new_spec
from director import validate_spec
class CameraTests(unittest.TestCase):
    def setUp(self):
        self.s=new_spec();self.s.update(replay='Example.mcpr',label='a');self.s['keyframes'][0]['rotation'][2]=7
    def test_projection_inverts(self):
        for ax in ((0,1),(0,2)):
            f,inv=project([[-158,63,279],[-156,72,301]],ax,(420,280))
            for pair in [(-158,63),(-156,301),(0,0)]:
                for actual,expected in zip(inv(*f(*pair)),pair):self.assertAlmostEqual(actual,expected,places=8)
    def test_aim_and_rise(self):
        original=copy.deepcopy(self.s);w=refine(self.s,rise=2,target=(4,69,0))
        self.assertEqual(self.s,original);self.assertEqual(w['keyframes'][0]['rotation'][0],-90)
        self.assertEqual(w['keyframes'][0]['rotation'][2],7);self.assertGreater(w['keyframes'][0]['rotation'][1],0)
    def test_time_and_distance(self):
        w=refine(self.s,speed=2);self.assertEqual(w['keyframes'][1]['t'],1500);self.assertEqual(w['keyframes'][1]['replayMs'],3000)
        self.assertEqual(frame_stats(w)[0]['replay_speed'],2)
        w=refine(self.s,target=(0,68,0),radius_scale=2,orbit=90,aim=False);self.assertAlmostEqual(w['keyframes'][1]['position'][0],-6)
    def test_bad_refines(self):
        for args in ({'orbit':60},{'shift':(float('nan'),0,0)},{'target':(0,68,0)},{'rise':4000}):
            with self.assertRaises(ValueError):refine(self.s,**args)
        with self.assertRaises(ValueError):refine(dict(replay='demo.mcpr',preset='p'),rise=2)
    def test_actual_cli_playlist_and_no_overwrite(self):
        with tempfile.TemporaryDirectory() as tmp:
            rd=Path(tmp);fp=rd/'a.json';out=rd/'draft.json';fp.write_text(json.dumps({'shots':[self.s]}),encoding='utf8')
            cmd=[sys.executable,str(ROOT/'tools/camera_editor.py'),str(fp),str(out),'--label','a','--rise','1']
            a=subprocess.run(cmd,text=True,capture_output=True);self.assertEqual(a.returncode,0,a.stderr)
            self.assertEqual(json.loads(out.read_text())['shots'][0]['keyframes'][0]['position'][1],69)
            self.assertNotEqual(subprocess.run(cmd,capture_output=True).returncode,0)
    def test_published_samples(self):
        for name in ['camera','preset']:
            self.assertTrue(validate_spec(json.loads((ROOT/'examples'/f'{name}.json').read_text(encoding='utf8')))['id'])
if __name__=='__main__':unittest.main()
