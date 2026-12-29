package cn.gtnh.chronicle.director;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Local ReplayMod adapter. The ABI is intentionally pinned to the official
 * Strawxg Replaymod-For-GTNH V2.0 binary. No ReplayMod classes are redistributed,
 * shaded, or present in the compile-time mod dependency graph.
 *
 * All Minecraft/replay/GL access is on the client thread. The caller owns the
 * local consent gate, archive copy, job directories, queue serialization, and
 * output publication. See docs/REPLAY_ABI.md for the exact checked contracts.
 */
final class ReplayAdapter {
    interface Watch {
        boolean cancelled();
        void progress(int frames, int total);
        default void startup(String phase) {}
        default void warning(String code) {}
    }

    // An unexpected render failure may leave upstream GL/timer state half-set.
    // Do not start another job after such an error; require a client restart.
    private static volatile boolean healthy = true;
    private static Active active;
    private static final String BASE = "com.replaymod.";
    private static final String CAMERA_POSITION="camera:position", CAMERA_ROTATION="camera:rotation";
    private static final String OUTPUT_NAME = "[A-Za-z0-9][A-Za-z0-9._-]{0,119}\\.mp4";

    private ReplayAdapter() { }

    static boolean available() {
        if (!healthy) return false;
        try {
            return cls(BASE + "replay.ReplayModReplay").getField("instance").get(null) != null;
        } catch (ReflectiveOperationException | LinkageError e) {
            return false;
        }
    }


    static boolean healthy() { return healthy; }

    /**
     * Opening returns immediately after establishing ReplayMod's asynchronous connection. Never
     * drain the packet recording in the opening callback: GuiOpeningReplay must receive normal MC
     * ticks so its network manager can process FML login and install the world and camera.
     */
    static Session open(Path copy, String preset, Path output, Path ffmpeg,
                        int width, int height, int fps, int mbps, Path wav, Watch watch) throws Exception {
        if (!healthy || active != null) throw new IOException("Client not ready for another render");
        checkInputs(copy, preset, output, ffmpeg, width, height, fps, mbps);
        requireClientThread();
        checkCancel(watch);
        Session session = new Session(output, ffmpeg, width, height, fps, mbps, wav, watch);
        try {
            session.open(copy, preset);
            return session;
        } catch (Exception e) {
            throw session.close(e);
        } catch (LinkageError e) {
            healthy=false;
            throw session.close(new IOException("Replay API unavailable; restart the client", e));
        }
    }

    static final class Session {
        final Path output, ffmpeg, wav;
        GameSoundCapture capture;
        Map<String,Object> audioEvidence=java.util.Collections.emptyMap();
        final int width, height, fps, mbps;
        final Watch watch;
        final Class<?> replayModClass, replayFileClass, handlerClass, senderClass, rendererClass, timelineClass;
        final Object replayMod, core, mc, previousScreen;
        final Method getHandler, integrated, display;
        final Field world, screen;
        final ClientSnapshot snapshot;
        Object replayFile, ownedHandler, timeline, renderer, sender, overlayInput;
        Field positionPacket;
        Method hasDeferred;
        String lastStartupState="";
        int startupLogs;
        WarmupGate warmup;
        TerrainProbe terrain;
        long lastSeekTick;
        Object posedWorld,posedCamera;
        boolean warmupFrozen;
        double warmupSpeed=1.0;
        int expectedFrames, firstSource;
        boolean attemptedStart, rendererReturned, closed;
        final StartupGate gate = new StartupGate();

        Session(Path output, Path ffmpeg, int width, int height, int fps, int mbps, Path wav, Watch watch) throws Exception {
            this.wav=wav; this.output=output; this.ffmpeg=ffmpeg; this.width=width; this.height=height;
            this.fps=fps; this.mbps=mbps; this.watch=watch;
            replayModClass = cls(BASE + "replay.ReplayModReplay");
            replayFileClass = cls(BASE + "replaystudio.replay.ReplayFile");
            handlerClass = cls(BASE + "replay.ReplayHandler");
            senderClass = cls(BASE + "replay.ReplaySender");
            rendererClass = cls(BASE + "render.rendering.VideoRenderer");
            timelineClass = cls(BASE + "replaystudio.pathing.path.Timeline");
            replayMod = replayModClass.getField("instance").get(null);
            if (replayMod == null) throw new IOException("ReplayMod is not initialized");
            getHandler = replayModClass.getMethod("getReplayHandler");
            if (invoke(getHandler, replayMod) != null) throw new IOException("A replay is already open; close it before rendering jobs");
            core = invoke(replayModClass.getMethod("getCore"), replayMod);
            mc = invoke(core.getClass().getMethod("getMinecraft"), core);
            world = field(mc.getClass(), "theWorld", "field_71441_e");
            integrated = method(mc.getClass(), new Class<?>[0], "isIntegratedServerRunning", "func_71387_A");
            if (world.get(mc) != null || Boolean.TRUE.equals(invoke(integrated, mc))) {
                throw new IOException("Exit the current world/server before rendering");
            }
            // A startup/connection/error screen is not the main menu. The outer
            // gate also checks this, but enforce it here independently before opening.
            screen = field(mc.getClass(), "currentScreen", "field_71462_r");
            previousScreen = screen.get(mc);
            if (!isMainMenu(previousScreen)) throw new IOException("Render jobs start from the main menu only");
            display = method(mc.getClass(), cls("net.minecraft.client.gui.GuiScreen"),
                    "displayGuiScreen", "func_147108_a");
            snapshot = new ClientSnapshot(mc);
            if(wav!=null) GameSoundCapture.requireReady(mc,snapshot.gains());
            final String[] compat = (String[]) invoke(rendererClass.getMethod("checkCompat"), null);
            if (compat != null) throw new IOException("ReplayMod reports incompatible render settings; inspect the client");
        }

        void open(Path copy, String preset) throws Exception {
            // Explicit isolated cache, identical to ReplayMod.openReplay's
            // ZipReplayFile constructor, but no writes under replay_recordings.
            final Class<?> studio = cls(BASE + "replaystudio.Studio");
            final Object replayStudio = newObject(cls(BASE + "replaystudio.studio.ReplayStudio").getConstructor());
            final Class<?> zipClass = cls(BASE + "replaystudio.replay.ZipReplayFile");
            final Path cache = copy.resolveSibling(copy.getFileName() + ".cache");
            if (Files.exists(cache, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Staged replay cache already exists; use a fresh job staging directory");
            replayFile = newObject(zipClass.getConstructor(studio, File.class, File.class, File.class),
                    replayStudio, copy.toFile(), copy.toFile(), cache.toFile());
            checkCancel(watch);
            // Preflight the same installed-mod compatibility test as ReplayMod.
            // The native startReplay(true,true) would otherwise show a prompt
            // and return null; never auto-approve a missing/different mod.
            Collection<?> modInfo = (Collection<?>) invoke(replayFileClass.getMethod("getModInfo"), replayFile);
            Object difference = newObject(cls(BASE + "core.utils.ModCompat$ModInfoDifference")
                    .getConstructor(Collection.class), modInfo);
            Collection<?> missing = (Collection<?>) invoke(difference.getClass().getMethod("getMissing"), difference);
            Map<?, ?> differing = (Map<?, ?>) invoke(difference.getClass().getMethod("getDiffering"), difference);
            if (!missing.isEmpty() || !differing.isEmpty()) {
                throw new IOException("Recording/client mod mismatch: missing=" + missing.size()
                        + ", differing=" + differing.size() + ". Use the matching recorded GTNH mod set.");
            }
            Object metadata = invoke(replayFileClass.getMethod("getMetaData"), replayFile);
            int duration = ((Number) invoke(metadata.getClass().getMethod("getDuration"), metadata)).intValue();
            if (duration <= 0) throw new IOException("Replay duration is not valid");
            int fileFormatVersion = ((Number) invoke(metadata.getClass().getMethod("getFileFormatVersion"), metadata)).intValue();
            int protocol = ((Number) invoke(metadata.getClass().getMethod("getRawProtocolVersionOr0"), metadata)).intValue();
            int clientProtocol = ((Number) invoke(cls(BASE + "core.versions.MCVer").getMethod("getProtocolVersion"), null)).intValue();
            String mcVersion = (String) invoke(metadata.getClass().getMethod("getMcVersion"), metadata);
            if ((mcVersion != null && !mcVersion.isEmpty() && !"1.7.10".equals(mcVersion))
                    || (protocol != 0 && protocol != clientProtocol)
                    || !Boolean.TRUE.equals(invoke(core.getClass().getMethod("isCompatible", int.class, int.class), null, fileFormatVersion, protocol))) {
                throw new IOException("Replay metadata does not match the current 1.7.10 client/protocol");
            }
            final Object registry = newObject(cls(BASE + "simplepathing.SPTimeline").getConstructor());
            Map<?, ?> timelines = (Map<?, ?>) invoke(replayFileClass.getMethod("getTimelines",
                    cls(BASE + "replaystudio.pathing.PathingRegistry")), replayFile, registry);
            if (!timelines.containsKey(preset)) throw new IOException("Named timeline preset is missing: " + preset);
            timeline = timelines.get(preset);
            expectedFrames = validateTimeline(timelineClass, timeline, duration, fps, watch);
            checkCancel(watch);

            // Use the normal interactive viewer's (checkCompatibility=true, async=true).
            // Check again immediately before calling; the API would close an
            // already-open replay itself if called indiscriminately.
            if (invoke(getHandler, replayMod) != null || world.get(mc) != null || Boolean.TRUE.equals(invoke(integrated, mc))
                    || !isMainMenu(field(mc.getClass(), "currentScreen", "field_71462_r").get(mc))) {
                throw new IOException("Client left the idle main menu");
            }
            attemptedStart = true;
            snapshot.focus.acquire(); // only in the owned job, before the first replay frame
            try {
                ownedHandler = invoke(replayModClass.getMethod("startReplay", replayFileClass, boolean.class, boolean.class),
                        replayMod, replayFile, true, true);
            } catch (Exception e) {
                // The upstream constructor opens its embedded network channel
                // before assigning getReplayHandler(); a partial start is not
                // safe to continue batching, even if world is still null.
                healthy = false;
                throw new IOException("Replay failed to open completely; restart client before continuing", e);
            }
            if (ownedHandler == null) throw new IOException("ReplayMod declined opening the staged replay");
            if (invoke(getHandler, replayMod) != ownedHandler) throw new IOException("Replay ownership was lost");
            Class<?> property = cls(BASE + "replaystudio.pathing.property.Property");
            Object time = invoke(timelineClass.getMethod("getProperty", String.class), timeline, "timestamp");
            firstSource = ((Number)value(timelineClass.getMethod("getValue", property, long.class), timeline, time, 0L)).intValue();
            sender=invoke(handlerClass.getMethod("getReplaySender"),ownedHandler);
            // The V2.0 overlay automatically mounts its own screen when its cursor becomes
            // visible (AbstractGuiOverlay.updateUserInputGui). It is not an unrelated GUI.
            Object overlay=invoke(handlerClass.getMethod("getOverlay"),ownedHandler);
            Field input=cls(BASE+"lib.de.johni0702.minecraft.gui.container.AbstractGuiOverlay").getDeclaredField("userInputGuiScreen");
            input.setAccessible(true);
            overlayInput=input.get(overlay);
            positionPacket=cls(BASE+"replay.FullReplaySender").getDeclaredField("hasWorldLoaded");
            positionPacket.setAccessible(true);
            hasDeferred=cls("com.gtnh.replaycompat.util.NullWorldGuard").getMethod("hasDeferred");
            gate.opened(System.nanoTime());
            watch.startup("world");
        }

        // Called once per genuine END render frame (also runs while replay time is paused).
        // It returns to Minecraft immediately if the native loader still needs more ticks.
        boolean ready(long clientTick) throws Exception {
            requireClientThread();
            checkCancel(watch);
            Object current=invoke(getHandler,replayMod);
            if(current!=ownedHandler)throw new StartupGate.Failure("startup_ownership_lost",
                    "本任务的回放已关闭或被替换，未开始渲染。",current==null?"handler=closed":"handler=replaced");
            if(Boolean.TRUE.equals(invoke(integrated,mc)))throw new StartupGate.Failure("startup_other_world",
                    "游戏已切换至真实世界，未开始渲染。","integratedServer=true");
            Object gui=screen.get(mc),w=world.get(mc),camera=invoke(handlerClass.getMethod("getCameraEntity"),ownedHandler);
            String name=gui==null?"none":gui.getClass().getName();
            if(!name.matches("[A-Za-z0-9_.$]{1,240}"))name="unknown";
            boolean loading=name.equals(BASE+"replay.gui.screen.GuiOpeningReplay")
                    || name.equals("net.minecraft.client.gui.GuiDownloadTerrain");
            StartupGate.ScreenKind kind=StartupGate.screen(gui,overlayInput,loading);
            boolean position=positionPacket.getBoolean(sender);
            boolean deferred=Boolean.TRUE.equals(invoke(hasDeferred,null));
            String state="screen="+kind+"("+name+") world="+(w!=null)+" camera="+(camera!=null)
                    +" position="+position+" deferred="+deferred;
            // Redacted transition-only logging: no job paths, server/player identifiers or packet data.
            if(!state.equals(lastStartupState)&&startupLogs++<24)
                startupLog(state);
            lastStartupState=state;
            String diagnostic=state+" clockMs="+invoke(senderClass.getMethod("currentTimeStamp"),sender);
            // Do not override settings while an unrelated UI is on screen; never dismiss
            // an intentional pause or options menu. Re-acquire only when our replay resumes.
            if(kind==StartupGate.ScreenKind.OTHER)snapshot.focus.release();
            else snapshot.focus.acquire();
            String uiPhase=kind==StartupGate.ScreenKind.OTHER?
                    (!snapshot.foreground()?"foreground":name.equals("net.minecraft.client.gui.GuiIngameMenu")?"manual_pause":"screen"):null;
            long now=System.nanoTime();
            if(!gate.started()){
                boolean ready=gate.ready(now,clientTick,w,camera,position,deferred,kind,diagnostic);
                watch.startup(uiPhase==null?gate.phase:uiPhase);
                if(!ready)return false;
                // The native timeline player will also call setSyncModeAndWait. Doing so
                // once here lets us feed bounded monotonic batches before encoder setup.
                invoke(senderClass.getMethod("setSyncModeAndWait"),sender);
                int primed=((Number)invoke(senderClass.getMethod("currentTimeStamp"),sender)).intValue();
                warmup=new WarmupGate(primed,firstSource,now);
                terrain=TerrainProbe.create();
                lastSeekTick=clientTick;
                startupLog("phase=preseek primedMs="+primed+" targetMs="+warmup.target+" firstSourceMs="+firstSource);
                watch.startup("seek");
                return false;
            }
            warmup.checkDeadline(now);
            boolean sceneReady=(kind==StartupGate.ScreenKind.CLEAR||kind==StartupGate.ScreenKind.OWNED_INPUT)
                    && w!=null&&camera!=null&&position&&!deferred;
            if(!sceneReady){
                if(warmup.hasPose()){
                    if(w==null||camera==null||deferred)resumeWarmupClock();
                    warmup.resetPose();
                }
                watch.startup(uiPhase!=null?uiPhase:deferred?"packets":"seek");
                return false;
            }
            if(!warmup.reached()){
                // A real normal tick between requests lets dimension/world transitions and
                // deferred network packets settle; we never pump the whole recording at once.
                if(clientTick==lastSeekTick)return false;
                int next=warmup.next();
                invoke(senderClass.getMethod("sendPacketsTill",int.class),sender,next);
                warmup.advanced(((Number)invoke(senderClass.getMethod("currentTimeStamp"),sender)).intValue());
                lastSeekTick=clientTick;
                watch.startup("seek");
                return false;
            }
            if(!warmup.hasPose()||w!=posedWorld||camera!=posedCamera){
                // At least one normal tick after the final preseek packet. If a UI interrupted
                // warmup while the native timer was frozen, briefly restore that timer first.
                if(warmupFrozen){resumeWarmupClock();lastSeekTick=clientTick;warmup.resetPose();return false;}
                if(clientTick==lastSeekTick)return false;
                applyInitialPose();
                warmupSpeed=((Number)invoke(senderClass.getMethod("getReplaySpeed"),sender)).doubleValue();
                if(warmupSpeed<=0.0)warmupSpeed=1.0;
                invoke(senderClass.getMethod("setReplaySpeed",double.class),sender,0.0);
                warmupFrozen=true;
                posedWorld=w;posedCamera=camera;
                warmup.posed(now);
                startupLog("phase=mesh_warmup replayMs="+warmup.target+" probe="+(terrain!=null));
                watch.startup("warmup");
                return false;
            }
            TerrainProbe.Sample sample=terrain==null?new TerrainProbe.Sample(false,-1,false,-1):terrain.sample(w);
            watch.startup("warmup");
            if(!warmup.meshReady(now,sample.known,sample.visible,sample.idle))return false;
            startupLog("phase=mesh_ready visible="+sample.visible+" busy="+sample.busy+" idle="+sample.idle
                    +" warning="+(warmup.warning().isEmpty()?"none":warmup.warning()));
            if(!warmup.warning().isEmpty())watch.warning(warmup.warning());
            resumeWarmupClock();
            return true;
        }

        private void applyInitialPose()throws Exception{
            // Apply only the two camera properties, not Timeline.applyToGame() (which
            // also advances its timestamp). The real first source/output frame is unchanged.
            InitialPose pose=resolveInitialPose(timelineClass,timeline);
            pose.position.apply(ownedHandler);
            pose.rotation.apply(ownedHandler);
        }
        private void resumeWarmupClock()throws Exception{
            if(warmupFrozen){
                invoke(senderClass.getMethod("setReplaySpeed",double.class),sender,warmupSpeed);
                warmupFrozen=false;
            }
        }

        void renderReady() throws Exception {
            requireClientThread();
            checkCancel(watch);
            Object gui=screen.get(mc);
            if (!gate.started() || invoke(getHandler,replayMod)!=ownedHandler || world.get(mc)==null
                    || invoke(handlerClass.getMethod("getCameraEntity"),ownedHandler)==null
                    || Boolean.TRUE.equals(invoke(integrated,mc)) || (gui!=null&&gui!=overlayInput))
                throw new StartupGate.Failure("startup_handoff_changed",
                        "开始渲染前回放的世界、界面或控制权发生变化。","handoff=changed");
            // Native renderer will re-enter the unchanged timeline and preroll at its original timestamp.
            // Sync handoff is idempotent here; currentTimeStamp remains the actual packet clock.
            invoke(senderClass.getMethod("setSyncModeAndWait"),sender);
            int primed=((Number)invoke(senderClass.getMethod("currentTimeStamp"),sender)).intValue();
            startupLog("handoff=sync packetMs="+primed+" firstSourceMs="+firstSource);
            StartupGate.checkPreroll(primed,firstSource);
            final Class<?> settingsClass = cls(BASE + "render.RenderSettings");
            final Object settings = createSettings(settingsClass, output, ffmpeg, width, height, fps, mbps);
            try {
                renderer = newObject(rendererClass.getConstructor(settingsClass, handlerClass, timelineClass),
                        settings, ownedHandler, timeline);
            } catch (Exception e) {
                // Constructor starts FFmpeg before creating the capture pipeline.
                // An exception other than an immediate executable/argument
                // launch failure may leave resources owned by the upstream mod.
                String type = e.getClass().getName();
                if (!type.endsWith("$NoFFmpegException") && !type.endsWith("$FFmpegStartupException")) healthy = false;
                throw e;
            }
            if(wav!=null){
                try {
                    final Object property=invoke(timelineClass.getMethod("getProperty",String.class),timeline,"timestamp");
                    final Method getValue=timelineClass.getMethod("getValue",cls(BASE+"replaystudio.pathing.property.Property"),long.class);
                    capture=new GameSoundCapture(wav,ffmpeg,renderer,ownedHandler,mc,snapshot.gains(),expectedFrames,fps,
                            at->((Number)value(getValue,timeline,property,at)).doubleValue());
                    capture.install();
                } catch(Exception|LinkageError e){throw GameSoundCapture.fail("无法接入游戏声音或视频帧时钟："+e.getMessage(),e);}
            }
            active = new Active(renderer, rendererClass, watch, expectedFrames);
            watch.progress(0, expectedFrames);
            // renderVideo pumps its own GUI and MC tick loop. Do not call this
            // on a worker thread, and do not await another client task here.
            boolean complete;
            try {
                complete = Boolean.TRUE.equals(invoke(rendererClass.getMethod("renderVideo"), renderer));
                rendererReturned = true;
            } catch (Exception e) {
                // The pinned implementation has no setup/finish finally path.
                // Its GUI cancel is supported; other throws require restart.
                healthy = false;
                if (watch.cancelled() || (active != null && active.cancelIssued)) {
                    InterruptedIOException cancelled = new InterruptedIOException("Render cancelled; client restart required due to renderer error");
                    cancelled.addSuppressed(e);
                    throw cancelled;
                }
                throw new IOException("ReplayMod renderer failed; restart the client before further jobs", e);
            }
            if(capture!=null && capture.failure()!=null)throw GameSoundCapture.fail("音效捕获失败："+capture.failure().getMessage(),capture.failure());
            if (!complete || watch.cancelled() || active.cancelIssued) {
                throw new InterruptedIOException("Render cancelled");
            }
            final int done = ((Number) invoke(rendererClass.getMethod("getFramesDone"), renderer)).intValue();
            final int total = ((Number) invoke(rendererClass.getMethod("getTotalFrames"), renderer)).intValue();
            if (done < total || total != expectedFrames) {
                throw new IOException("ReplayMod returned incomplete frames (" + done + "/" + total
                        + ", expected " + expectedFrames + ")");
            }
            // renderVideo closes the native pipeline/FFmpeg writer. Check a
            // real encoder exit status as its own close() ignores nonzero codes.
            final Process encoder = encoderProcess(renderer, rendererClass);
            if (encoder == null || encoder.isAlive() || encoder.exitValue() != 0) {
                throw new IOException("FFmpeg did not finish successfully; inspect local export.log");
            }
            if (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) || Files.size(output) < 1024L) {
                throw new IOException("No usable MP4 was written");
            }
            if(capture!=null){capture.close(true);audioEvidence=capture.evidence();}
            watch.progress(done, total);
        }

        /** Close at most once. Never end a replacement replay or return a player to the menu. */
        Exception close(Exception pending) {
            if (closed) return pending;
            closed=true;
            active = null;
            if(capture!=null)try{capture.close(false);}catch(Exception e){pending=append(pending,e);}
            // Best-effort cancellation/encoder cleanup of our own renderer on
            // unexpected failure. If the process remains alive, no next job.
            if (renderer != null && !rendererReturned) {
                healthy = false;
                try {
                    invoke(rendererClass.getMethod("cancel"), renderer);
                    Process encoder = encoderProcess(renderer, rendererClass);
                    if (encoder != null && encoder.isAlive()) encoder.destroy();
                } catch (Exception e) { pending = append(pending, e); }
            }
            boolean restore = false;
            try {
                Object current = invoke(getHandler, replayMod);
                if (ownedHandler != null && current == ownedHandler && Boolean.TRUE.equals(invoke(integrated,mc))) {
                    // Do not let native endReplay unload an unrelated integrated server.
                    healthy=false;
                } else if (ownedHandler != null && current == ownedHandler) {
                    restore = true;
                    invoke(handlerClass.getMethod("endReplay"), ownedHandler);
                    if (invoke(getHandler,replayMod)!=null || world.get(mc)!=null || Boolean.TRUE.equals(invoke(integrated,mc))) {
                        healthy=false;
                        pending=append(pending,new IOException("Replay cleanup incomplete; restart the client"));
                    } else {
                        invoke(display,mc,previousScreen);
                    }
                } else if (ownedHandler == null && replayFile != null && current == null) {
                    invoke(replayFileClass.getMethod("close"), replayFile);
                    if (attemptedStart) healthy=false;
                }
            } catch (Exception | LinkageError e) {
                healthy=false; pending=append(pending,new IOException("Replay cleanup incomplete; restart the client",e));
            }
            if (restore) try { snapshot.restore(); }
            catch (Exception e) { healthy=false;pending=append(pending,e); }
            try { snapshot.focus.release(); }
            catch (Exception e) { healthy=false;pending=append(pending,e); }
            return pending;
        }
    }

    static void startupLog(String note){System.out.println("[Chronicle Director] Startup "+note);}

    /** Called from the busy branch of FML ClientTickEvent, never a worker. */
    static void poll() {
        Active a = active;
        if (a == null || a.thread != Thread.currentThread()) return;
        try {
            if (!a.cancelIssued && a.watch.cancelled()) {
                a.cancelIssued = true;
                invoke(a.cancel, a.renderer);
            }
            long ns = System.nanoTime();
            if (ns - a.lastProgress >= 250_000_000L) {
                a.lastProgress = ns;
                int done = ((Number) invoke(a.done, a.renderer)).intValue();
                int total = ((Number) invoke(a.total, a.renderer)).intValue();
                a.watch.progress(Math.max(0, done), total > 0 ? total : a.expected);
            }
        } catch (Exception e) {
            // Leave the native render GUI functional and stop safely once the
            // renderer returns. Do not throw from a reentrant FML tick.
            a.cancelIssued = true;
            healthy = false;
            try { invoke(a.cancel, a.renderer); } catch (Exception ignored) { }
        }
    }

    private static final class Active {
        final Object renderer;
        final Method cancel, done, total;
        final Watch watch;
        final Thread thread = Thread.currentThread();
        final int expected;
        long lastProgress;
        boolean cancelIssued;
        Active(Object renderer, Class<?> type, Watch watch, int expected) throws Exception {
            this.renderer = renderer;
            this.watch = watch;
            this.expected = expected;
            cancel = type.getMethod("cancel");
            done = type.getMethod("getFramesDone");
            total = type.getMethod("getTotalFrames");
        }
    }

    private static void checkInputs(Path copy, String preset, Path output, Path ffmpeg,
                                    int width, int height, int fps, int mbps) throws IOException {
        if (preset == null || preset.length() > 256 || preset.indexOf('\0') >= 0) throw new IOException("Invalid timeline preset");
        if (!Files.isRegularFile(copy, LinkOption.NOFOLLOW_LINKS) || !copy.toString().endsWith(".mcpr")) throw new IOException("Staged .mcpr missing");
        if (!output.getFileName().toString().matches(OUTPUT_NAME) || Files.exists(output, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Output must be a fresh ASCII MP4 basename (letters, digits, dot, underscore, dash)");
        }
        String executable = ffmpeg.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!executable.equals("ffmpeg") && !executable.equals("ffmpeg.exe")) throw new IOException("Invalid FFmpeg executable name");
        if (!Files.isRegularFile(ffmpeg, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(ffmpeg)) throw new IOException("FFmpeg executable missing or not executable");
        if (width < 16 || height < 16 || width > 4096 || height > 4096 || (width & 1) != 0 || (height & 1) != 0
                || fps < 1 || fps > 120 || mbps < 1 || mbps > 200) throw new IOException("Invalid video dimensions, FPS or bitrate");
    }

    private static Object createSettings(Class<?> type, Path output, Path ffmpeg, int width, int height,
                                         int fps, int mbps) throws Exception {
        final Class<?> renderMethod = cls(BASE + "render.RenderSettings$RenderMethod");
        final Class<?> encoding = cls(BASE + "render.RenderSettings$EncodingPreset");
        final Class<?> aa = cls(BASE + "render.RenderSettings$AntiAliasing");
        // No caller-provided command or arguments. Native FFmpegWriter uses
        // ProcessBuilder argv (not shell) and safe filename substitution.
        // Fixed libx264 H264, yuv420p, silent, no overwrite, local stdin only.
        // Use MP4_CUSTOM so the fork's hardware autodetection cannot rewrite
        // the bitrate/command from a previously selected user GUI profile.
        final String arguments = "-nostdin -n -protocol_whitelist file,pipe -f rawvideo -pix_fmt bgra -s %WIDTH%x%HEIGHT% -r %FPS% -i pipe:0 "
                + "%FILTERS% -an -c:v libx264 -preset fast -b:v %BITRATE% -pix_fmt yuv420p -movflags +faststart \"%FILENAME%\"";
        return newObject(type.getConstructor(renderMethod, encoding, int.class, int.class, int.class, int.class,
                File.class, boolean.class, boolean.class, boolean.class, boolean.class,
                cls(BASE + "lib.de.johni0702.minecraft.gui.utils.lwjgl.ReadableColor"), int.class, int.class,
                boolean.class, boolean.class, boolean.class, aa, String.class, String.class, boolean.class),
                constant(renderMethod, "DEFAULT"), constant(encoding, "MP4_CUSTOM"), width, height, fps,
                Math.multiplyExact(mbps, 1_000_000), output.toFile(), false, false, false, false,
                null, 360, 180, false, false, false, constant(aa, "NONE"), ffmpeg.toString(), arguments, false);
    }

    // Validate deserialized paths using the exact fork's own interpolation at
    // every output-frame time (not an approximation of cubic or wrapped angles).
    private static int validateTimeline(Class<?> timelineType, Object timeline, int replayDuration,
                                       int fps, Watch watch) throws Exception {
        if (timeline == null) throw new IOException("Timeline is empty");
        Class<?> pathType = cls(BASE + "replaystudio.pathing.path.Path");
        Class<?> keyType = cls(BASE + "replaystudio.pathing.path.Keyframe");
        Class<?> propertyType = cls(BASE + "replaystudio.pathing.property.Property");
        Method getValue = timelineType.getMethod("getValue", propertyType, long.class);
        Method getProperty = timelineType.getMethod("getProperty", String.class);
        Object timestamp = invoke(getProperty, timeline, "timestamp");
        Object position = invoke(getProperty, timeline, CAMERA_POSITION);
        Object rotation = invoke(getProperty, timeline, CAMERA_ROTATION);
        Object interpolationFixed = invoke(getProperty, timeline, "interpolationFixed");
        if (timestamp == null || position == null || rotation == null) throw new IOException("Required camera/time properties missing");
        List<?> paths = (List<?>) invoke(timelineType.getMethod("getPaths"), timeline);
        if (paths.size() != 2) throw new IOException("Expected exactly two active camera/time paths");
        long end = -1;
        for (int i = 0; i < 2; i++) {
            Object path = paths.get(i);
            if (!Boolean.TRUE.equals(invoke(pathType.getMethod("isActive"), path))) throw new IOException("Inactive timeline path");
            Collection<?> frames = (Collection<?>) invoke(pathType.getMethod("getKeyframes"), path);
            if (frames.size() < 2 || frames.size() > 2048) throw new IOException("Timeline path requires 2..2048 keyframes");
            long last = -1;
            for (Object key : frames) {
                long t = ((Number) invoke(keyType.getMethod("getTime"), key)).longValue();
                if ((last < 0 && t != 0) || t <= last) throw new IOException("Timeline must start at zero and use increasing keyframe times");
                Collection<?> properties = (Collection<?>) invoke(keyType.getMethod("getProperties"), key);
                if (i == 0 && (!properties.contains(timestamp) || properties.size() != 1)) throw new IOException("Unsupported time keyframe");
                if (i == 1 && (!properties.contains(position) || !properties.contains(rotation)
                        || properties.size() != (properties.contains(interpolationFixed) ? 3 : 2))) {
                    throw new IOException("Camera keyframes require position and rotation only (no spectator binding)");
                }
                last = t;
            }
            invoke(pathType.getMethod("updateAll"), path);
            if (end >= 0 && end != last) throw new IOException("Camera/time path lengths differ");
            end = last;
        }
        if (end <= 0 || end > 600_000L) throw new IOException("Clip duration must be 1ms..10 minutes");
        final int frameCount = (int) (end * fps / 1000L);
        if (frameCount <= 0) throw new IOException("Timeline shorter than one output frame");
        int previousReplayMs = -1;
        for (int frame = 0; frame <= frameCount; frame++) {
            if ((frame & 255) == 0) checkCancel(watch);
            long at = frame == frameCount ? end : frame * 1000L / fps;
            int sourceMs = ((Number) value(getValue, timeline, timestamp, at)).intValue();
            if (sourceMs < previousReplayMs || sourceMs < 0 || sourceMs > replayDuration) {
                throw new IOException("Timeline maps outside the replay or backwards at " + at + "ms");
            }
            previousReplayMs = sourceMs;
            checkTriple(value(getValue, timeline, position, at), false);
            checkTriple(value(getValue, timeline, rotation, at), true);
        }
        return frameCount;
    }

    // The external property IDs include their group ("camera:"); validation and the
    // actual initial-pose handoff use the exact same identifiers.
    static final class PosePart {
        final String key;
        final Object property,value;
        final Method method;
        PosePart(String key,Object property,Object value,Method method){
            this.key=key;this.property=property;this.value=value;this.method=method;
        }
        void apply(Object handler)throws StartupGate.Failure{
            try{invoke(method,property,value,handler);}
            catch(Exception|LinkageError e){throw poseFailure("apply",key,e);}
        }
    }
    static final class InitialPose {
        final PosePart position,rotation;
        InitialPose(PosePart p,PosePart r){position=p;rotation=r;}
    }
    static InitialPose resolveInitialPose(Class<?> timelineClass,Object timeline)throws StartupGate.Failure{
        return new InitialPose(resolvePosePart(timelineClass,timeline,CAMERA_POSITION),resolvePosePart(timelineClass,timeline,CAMERA_ROTATION));
    }
    private static PosePart resolvePosePart(Class<?> timelineClass,Object timeline,String key)throws StartupGate.Failure{
        try{
            Class<?> property=cls(BASE+"replaystudio.pathing.property.Property");
            Method getter=timelineClass.getMethod("getValue",property,long.class);
            Method apply=property.getMethod("applyToGame",Object.class,Object.class);
            Object p=invoke(timelineClass.getMethod("getProperty",String.class),timeline,key);
            if(p==null)throw new IOException("Missing registered camera property");
            Object initial=value(getter,timeline,p,0L);
            return new PosePart(key,p,initial,apply);
        }catch(Exception|LinkageError e){throw poseFailure("read",key,e);}
    }
    private static StartupGate.Failure poseFailure(String operation,String key,Throwable e){
        boolean reading="read".equals(operation);
        StartupGate.Failure failure=new StartupGate.Failure(reading?"warmup_pose_read":"warmup_pose_apply",
                reading?"首帧预热：读取已注册的相机属性失败，未开始编码。":"首帧预热：将首帧机位应用到回放摄像机失败，未开始编码。",
                "phase=initial_pose_"+operation+" key="+key+" errorType="+e.getClass().getSimpleName());
        failure.initCause(e);
        return failure;
    }

    private static Object value(Method getValue, Object timeline, Object property, long at) throws Exception {
        Optional<?> result = (Optional<?>) invoke(getValue, timeline, property, at);
        if (!result.isPresent()) throw new IOException("Missing interpolated value at " + at + "ms");
        return result.get();
    }

    private static void checkTriple(Object tuple, boolean rotation) throws Exception {
        final Class<?> tripleType = cls(BASE + "lib.org.apache.commons.lang3.tuple.Triple");
        int component = 0;
        for (String side : new String[] {"getLeft", "getMiddle", "getRight"}) {
            Object value = invoke(tripleType.getMethod(side), tuple);
            if (!(value instanceof Number) || !Double.isFinite(((Number) value).doubleValue())) {
                throw new IOException("Non-finite interpolated camera value");
            }
            double v = ((Number) value).doubleValue();
            if (!rotation) {
                double max = component == 1 ? 4096.0 : 30_000_000.0;
                if (Math.abs(v) > max) throw new IOException("Interpolated camera path exceeds the Minecraft coordinate limit");
            } else if (component == 1 && Math.abs(Math.IEEEremainder(v, 360.0)) > 90.001) {
                throw new IOException("Interpolated camera pitch exceeds the permitted viewing range");
            }
            component++;
        }
    }

    private static boolean isMainMenu(Object screen) throws Exception {
        if (screen == null) return false;
        if (cls("net.minecraft.client.gui.GuiMainMenu").isInstance(screen)) return true;
        // GTNH's optional Custom Main Menu. Other custom screens are not idle.
        for (Class<?> type = screen.getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals("lumien.custommainmenu.gui.GuiCustom")) {
                Object config = type.getField("guiConfig").get(screen);
                return config != null && "mainmenu".equals(config.getClass().getField("name").get(config));
            }
        }
        return false;
    }

    private static void requireClientThread() throws Exception {
        if (!Boolean.TRUE.equals(invoke(cls(BASE + "core.versions.MCVer").getMethod("isOnMainThread"), null))) {
            throw new IllegalStateException("Replay adapter requires the Minecraft client/render thread");
        }
    }

    private static void checkCancel(Watch watch) throws InterruptedIOException {
        if (watch.cancelled()) throw new InterruptedIOException("Render cancelled");
    }

    private static Process encoderProcess(Object renderer, Class<?> type) throws Exception {
        Object writer = declaredField(type, "ffmpegWriter").get(renderer);
        return writer == null ? null : (Process) declaredField(writer.getClass(), "process").get(writer);
    }

    // Native renderer restores most settings when finish() runs. Protect the
    // user's in-memory audio/debug settings also on its exceptional exits.
    private static final class ClientSnapshot {
        final Object settings;
        final Field debug;
        final boolean debugValue;
        final SessionFlag focus;
        final Object[] categories;
        final float[] levels;
        final Method getLevel, setLevel;
        ClientSnapshot(Object mc) throws Exception {
            settings = field(mc.getClass(), "gameSettings", "field_71474_y").get(mc);
            debug = field(settings.getClass(), "showDebugInfo", "field_74330_P");
            debugValue = debug.getBoolean(settings);
            // MCP 1.7.10/SRG field confirmed in Angelica 2.2.53 FlybyRunner.
            focus = new SessionFlag(settings,field(settings.getClass(),"pauseOnLostFocus","field_82881_y"));
            Class<?> category = cls("net.minecraft.client.audio.SoundCategory");
            categories = category.getEnumConstants();
            levels = new float[categories.length];
            getLevel = method(settings.getClass(), category, "getSoundLevel", "func_151438_a");
            setLevel = method(settings.getClass(), new Class<?>[] {category, float.class}, "setSoundLevel", "func_151439_a");
            for (int i = 0; i < levels.length; i++) levels[i] = ((Number) invoke(getLevel, settings, categories[i])).floatValue();
        }
        Map<Object,Float> gains(){Map<Object,Float> copy=new java.util.HashMap<>();for(int i=0;i<levels.length;i++)copy.put(categories[i],levels[i]);return copy;}
        boolean foreground(){
            try{return Boolean.TRUE.equals(invoke(cls("org.lwjgl.opengl.Display").getMethod("isActive"),null));}
            catch(Exception|LinkageError ignored){return true;}
        }
        void restore() throws Exception {
            debug.setBoolean(settings, debugValue);
            for (int i = 0; i < levels.length; i++) {
                float level = ((Number) invoke(getLevel, settings, categories[i])).floatValue();
                if (Float.compare(level, levels[i]) != 0) invoke(setLevel, settings, categories[i], levels[i]);
            }
        }
    }

    private static Class<?> cls(String name) throws ClassNotFoundException { return Class.forName(name, false, ReplayAdapter.class.getClassLoader()); }
    private static Object constant(Class<?> type, String name) throws Exception { return type.getField(name).get(null); }
    private static Method method(Class<?> type, Class<?> arg, String... names) throws Exception {
        return method(type, new Class<?>[] {arg}, names);
    }
    private static Method method(Class<?> type, Class<?>[] args, String... names) throws Exception {
        for (String name : names) { try { return type.getMethod(name, args); } catch (NoSuchMethodException ignored) { } }
        throw new NoSuchMethodException(type.getName() + "." + String.join("/", names));
    }
    private static Field field(Class<?> type, String... names) throws Exception {
        for (String name : names) { try { return type.getField(name); } catch (NoSuchFieldException ignored) { } }
        throw new NoSuchFieldException(type.getName() + "." + String.join("/", names));
    }
    private static Field declaredField(Class<?> type, String name) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
    private static Object newObject(Constructor<?> ctor, Object... args) throws Exception {
        try { return ctor.newInstance(args); }
        catch (InvocationTargetException e) { throw unwrap(e.getCause()); }
    }
    private static Object invoke(Method method, Object target, Object... args) throws Exception {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException e) { throw unwrap(e.getCause()); }
    }
    private static Exception unwrap(Throwable cause) {
        if (cause instanceof Exception) return (Exception) cause;
        // VM resource failures are not ordinary recoverable job errors.
        if (cause instanceof VirtualMachineError) throw (VirtualMachineError) cause;
        if (cause instanceof ThreadDeath) throw (ThreadDeath) cause;
        return new IOException("ReplayMod API failed: " + cause.getClass().getSimpleName(), cause);
    }
    private static Exception append(Exception pending, Exception failure) {
        if (pending == null) return failure;
        if (pending != failure) pending.addSuppressed(failure);
        return pending;
    }
}
