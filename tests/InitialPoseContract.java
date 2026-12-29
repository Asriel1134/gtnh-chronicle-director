package cn.gtnh.chronicle.director;

import com.replaymod.lib.org.apache.commons.lang3.tuple.Triple;
import com.replaymod.pathing.properties.CameraProperties;
import com.replaymod.pathing.properties.TimestampProperty;
import com.replaymod.replaystudio.pathing.impl.TimelineImpl;
import com.replaymod.replaystudio.pathing.interpolation.LinearInterpolator;
import com.replaymod.replaystudio.pathing.path.Keyframe;
import com.replaymod.replaystudio.pathing.path.Path;
import com.replaymod.replaystudio.pathing.path.Timeline;

/** Runs the real external fork's timeline and camera-property code, without booting Minecraft. */
public final class InitialPoseContract {
    private static void check(boolean test,String why){if(!test)throw new AssertionError(why);}
    public static void main(String[] args)throws Exception{
        Timeline tl=new TimelineImpl();
        tl.registerProperty(CameraProperties.POSITION);
        tl.registerProperty(CameraProperties.ROTATION);
        tl.registerProperty(TimestampProperty.PROPERTY);
        Path camera=tl.createPath();camera.setActive(true);
        Keyframe k0=camera.insert(0),k1=camera.insert(1000);
        Triple<Double,Double,Double> pos=Triple.of(123.0,64.0,45.0);
        Triple<Float,Float,Float> rot=Triple.of(170.0f,18.0f,5.0f);
        k0.setValue(CameraProperties.POSITION,pos);k0.setValue(CameraProperties.ROTATION,rot);
        k1.setValue(CameraProperties.POSITION,Triple.of(140.0,72.0,46.0));
        k1.setValue(CameraProperties.ROTATION,Triple.of(190.0f,20.0f,6.0f));
        LinearInterpolator ci=new LinearInterpolator();
        ci.registerProperty(CameraProperties.POSITION);ci.registerProperty(CameraProperties.ROTATION);
        camera.getSegments().iterator().next().setInterpolator(ci);camera.updateAll();
        Path time=tl.createPath();time.setActive(true);
        time.insert(0).setValue(TimestampProperty.PROPERTY,120000);
        time.insert(1000).setValue(TimestampProperty.PROPERTY,121000);
        LinearInterpolator ti=new LinearInterpolator();ti.registerProperty(TimestampProperty.PROPERTY);
        time.getSegments().iterator().next().setInterpolator(ti);time.updateAll();
        check(tl.getProperty("position")==null&&tl.getProperty("rotation")==null,"unqualified IDs reproduce the original missing-property failure");
        ReplayAdapter.InitialPose pose=ReplayAdapter.resolveInitialPose(Timeline.class,tl);
        check(pose.position.property==CameraProperties.POSITION&&pose.rotation.property==CameraProperties.ROTATION,"production resolves the real camera properties");
        check(pos.equals(pose.position.value)&&rot.equals(pose.rotation.value),"production reads both first-frame values with native interpolation");
        check(tl.getValue(TimestampProperty.PROPERTY,0L).get()==120000,"source clock unchanged");
        // The real methods perform a CHECKCAST to ReplayHandler. Execute both through
        // the bridge with an intentionally invalid owner to verify receiver/argument
        // order and confirmed target type. A successful camera move needs an actual
        // ReplayHandler and Minecraft world; this test does not simulate that world.
        for(ReplayAdapter.PosePart part:new ReplayAdapter.PosePart[]{pose.position,pose.rotation}){
            try{part.apply(new Object());throw new AssertionError("accepted an unrelated owner");}
            catch(StartupGate.Failure e){
                check("warmup_pose_apply".equals(e.code),"specific native application diagnostic");
                check(e.getCause() instanceof ClassCastException,"real native method executed to its owner type check");
                check(e.getCause().getMessage().contains("com.replaymod.replay.ReplayHandler"),"native expects the owned ReplayHandler (not ReplayMod instance)");
            }
        }
        try{ReplayAdapter.resolveInitialPose(Timeline.class,new TimelineImpl());throw new AssertionError("accepted missing native properties");}
        catch(StartupGate.Failure e){check("warmup_pose_read".equals(e.code)&&e.diagnostic.contains("camera:position"),"specific safe lookup diagnostic");}
        System.out.println("PINNED_REPLAYMOD_NATIVE_INITIAL_POSE_RESOLVE_AND_APPLICATION_ABI_PASS");
    }
}
