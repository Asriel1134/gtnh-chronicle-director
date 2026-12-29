package cn.gtnh.chronicle.director;

import java.io.IOException;

/** Main-thread-only state machine. Native renderVideo may recursively emit tick/frame events. */
final class FrameDriver {
    interface Job {
        boolean ready() throws Exception;
        void render() throws Exception;
        void finish(Exception failure);
    }
    private Job waiting;
    void open(Job job){
        if(job==null || waiting!=null)throw new IllegalStateException("A replay is already opening");
        waiting=job;
    }
    void step(){
        final Job job=waiting;
        if(job==null)return;
        waiting=null; // Reentrant callback sees no job even if render pumps a nested frame loop.
        Exception failure=null;
        try{
            if(!job.ready()){waiting=job;return;}
            job.render();
        } catch(Exception e){failure=e;}
        catch(LinkageError e){failure=new IOException("Replay API unavailable; restart the client",e);}
        job.finish(failure);
    }
}
