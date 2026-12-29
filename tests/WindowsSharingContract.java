package cn.gtnh.chronicle.director;
import java.io.IOException;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.file.StandardOpenOption.READ;

public final class WindowsSharingContract {
    @SuppressWarnings({"rawtypes","unchecked"})
    public static void main(String[] args)throws Exception {
        if(!System.getProperty("os.name").startsWith("Windows"))throw new AssertionError("Windows required");
        OpenOption withoutDelete=(OpenOption)Enum.valueOf((Class)Class.forName("com.sun.nio.file.ExtendedOpenOption"),"NOSHARE_DELETE");
        Path dir=Files.createTempDirectory("director-share-test-"),status=dir.resolve("status.json");
        DirectorQueue.write(status,Json.obj("state","preparing"));
        try{
            // Demonstrate a *real* Win32 sharing violation before checking our retry.
            try(FileChannel pin=FileChannel.open(status,READ,withoutDelete)){
                boolean blocked=false;try{Files.delete(status);}catch(IOException expected){blocked=DirectorQueue.sharing(expected);}
                if(!blocked)throw new AssertionError("Native sharing violation not classified");
            }
            final CountDownLatch held=new CountDownLatch(1),release=new CountDownLatch(1);
            ExecutorService worker=Executors.newSingleThreadExecutor();
            try{
                Future<?> holder=worker.submit(()->{try(FileChannel pin=FileChannel.open(status,READ,withoutDelete)){
                    held.countDown();release.await(3,TimeUnit.SECONDS);Thread.sleep(75);
                }return null;});
                if(!held.await(5,TimeUnit.SECONDS))throw new AssertionError("Test handle was not acquired");
                release.countDown();DirectorQueue.write(status,Json.obj("state","succeeded"));holder.get();
                if(!DirectorQueue.read(status,4096).contains("succeeded"))throw new AssertionError("Update missing");
            }finally{release.countDown();worker.shutdownNow();}
            try(FileChannel pin=FileChannel.open(status,READ,withoutDelete)){
                boolean refused=false;try{DirectorQueue.write(status,Json.obj("state","wrong"));}
                catch(IOException expected){refused=DirectorQueue.sharing(expected);}
                if(!refused||!DirectorQueue.read(status,4096).contains("succeeded"))throw new AssertionError("Did not preserve last complete file");
            }
            try(DirectoryStream<Path> files=Files.newDirectoryStream(dir)){int n=0;for(Path p:files)n++;if(n!=1)throw new AssertionError("Temporary file leaked");}
            System.out.println("REAL_WINDOWS_SHARING_RETRY_AND_BOUNDED_FAILURE_PASS");
        }finally{Files.deleteIfExists(status);Files.deleteIfExists(dir);}
    }
}
