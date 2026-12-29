package cn.gtnh.chronicle.director;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Accepts an already-open local MC resource, not URLs/filenames from a replay. */
final class AudioDecode {
    private AudioDecode(){}
    static final int MAX_SOURCE=16*1024*1024, MAX_PCM=24*1024*1024;
    static byte[] bounded(InputStream in,int max)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buf=new byte[16384];int n;
        while((n=in.read(buf))!=-1){if(n>max-out.size())throw new IOException("音效文件超出安全长度");out.write(buf,0,n);}
        return out.toByteArray();
    }
    static short[] decode(Path ffmpeg,InputStream resource)throws Exception{
        final byte[] data;try(InputStream s=resource){data=bounded(s,MAX_SOURCE);}
        if(data.length<32||data[0]!='O'||data[1]!='g'||data[2]!='g'||data[3]!='S')throw new IOException("资源不是 Ogg 音效文件");
        // Replicate mono to L+R at unity; retain 2-channel assets. Unlike automatic
        // downmix, an ordinary mono file must not lose 3dB before spatial panning.
        String filter="aformat=sample_fmts=s16,pan=stereo|FL=FL+FC|FR=FR+FC";
        Process p=new ProcessBuilder(ffmpeg.toString(),"-nostdin","-hide_banner","-loglevel","error","-protocol_whitelist","pipe",
            "-f","ogg","-i","pipe:0","-map","0:a:0","-vn","-sn","-dn","-af",filter,"-ar","48000","-ac","2","-f","s16le","pipe:1").start();
        FutureTask<byte[]> output=new FutureTask<byte[]>(()->{try(InputStream s=p.getInputStream()){return bounded(s,MAX_PCM);}});
        FutureTask<Void> input=new FutureTask<Void>(()->{try(OutputStream s=p.getOutputStream()){s.write(data);}return null;});
        FutureTask<Void> errors=new FutureTask<Void>(()->{try(InputStream s=p.getErrorStream()){bounded(s,65536);}return null;});
        for(Runnable r:Arrays.asList(output,input,errors)){Thread t=new Thread(r,"Chronicle local SFX decoder");t.setDaemon(true);t.start();}
        try{
            if(!p.waitFor(25,TimeUnit.SECONDS))throw new IOException("解码游戏音效超时");
            input.get(2,TimeUnit.SECONDS);errors.get(2,TimeUnit.SECONDS);byte[] raw=output.get(2,TimeUnit.SECONDS);
            if(p.exitValue()!=0||raw.length<4||(raw.length&3)!=0)throw new IOException("FFmpeg 未能解码此游戏音效");
            short[] samples=new short[raw.length/2];for(int i=0;i<samples.length;i++)samples[i]=(short)((raw[2*i]&255)|(raw[2*i+1]<<8));return samples;
        }finally{if(p.isAlive()){p.destroyForcibly();p.waitFor(3,TimeUnit.SECONDS);}input.cancel(true);output.cancel(true);errors.cancel(true);}
    }
}
