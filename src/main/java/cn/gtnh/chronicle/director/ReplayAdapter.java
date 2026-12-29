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
    }

    private static final Watch NOOP = new Watch() {
        @Override public boolean cancelled() { return false; }
        @Override public void progress(int frames, int total) { }
    };
    // An unexpected render failure may leave upstream GL/timer state half-set.
    // Do not start another job after such an error; require a client restart.
    private static volatile boolean healthy = true;
    private static Active active;
    private static final String BASE = "com.replaymod.";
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

    static void render(Path copy, String preset, Path output, Path ffmpeg,
                       int width, int height, int fps, int mbps) throws Exception {
        render(copy, preset, output, ffmpeg, width, height, fps, mbps, NOOP);
    }

    static void render(Path copy, String preset, Path output, Path ffmpeg,
                       int width, int height, int fps, int mbps, Watch watch) throws Exception {
        if (!healthy) throw new IOException("ReplayMod needs a client restart after an interrupted renderer failure");
        if (active != null) throw new IOException("A render is already active");
        if (watch == null) throw new IllegalArgumentException("watch required");
        copy = copy.toAbsolutePath().normalize();
        output = output.toAbsolutePath().normalize();
        ffmpeg = ffmpeg.toAbsolutePath().normalize();
        checkInputs(copy, preset, output, ffmpeg, width, height, fps, mbps);
        requireClientThread();
        checkCancel(watch);

        final Class<?> replayModClass = cls(BASE + "replay.ReplayModReplay");
        final Class<?> replayFileClass = cls(BASE + "replaystudio.replay.ReplayFile");
        final Class<?> handlerClass = cls(BASE + "replay.ReplayHandler");
        final Class<?> senderClass = cls(BASE + "replay.ReplaySender");
        final Class<?> rendererClass = cls(BASE + "render.rendering.VideoRenderer");
        final Class<?> timelineClass = cls(BASE + "replaystudio.pathing.path.Timeline");
        final Object replayMod = replayModClass.getField("instance").get(null);
        if (replayMod == null) throw new IOException("ReplayMod is not initialized");
        final Method getHandler = replayModClass.getMethod("getReplayHandler");
        if (invoke(getHandler, replayMod) != null) throw new IOException("A replay is already open; close it before rendering jobs");
        final Object core = invoke(replayModClass.getMethod("getCore"), replayMod);
        final Object mc = invoke(core.getClass().getMethod("getMinecraft"), core);
        final Field world = field(mc.getClass(), "theWorld", "field_71441_e");
        final Method integrated = method(mc.getClass(), new Class<?>[0], "isIntegratedServerRunning", "func_71387_A");
        if (world.get(mc) != null || Boolean.TRUE.equals(invoke(integrated, mc))) {
            throw new IOException("Exit the current world/server before rendering");
        }
        // A startup/connection/error screen is not the main menu. The outer
        // gate also checks this, but enforce it here independently before opening.
        final Object previousScreen = field(mc.getClass(), "currentScreen", "field_71462_r").get(mc);
        if (!isMainMenu(previousScreen)) throw new IOException("Render jobs start from the main menu only");
        final Method display = method(mc.getClass(), cls("net.minecraft.client.gui.GuiScreen"),
                "displayGuiScreen", "func_147108_a");
        final ClientSnapshot snapshot = new ClientSnapshot(mc);

        final String[] compat = (String[]) invoke(rendererClass.getMethod("checkCompat"), null);
        if (compat != null) throw new IOException("ReplayMod reports incompatible render settings; inspect the client");

        Object replayFile = null;
        Object ownedHandler = null;
        Object renderer = null;
        Exception pending = null;
        boolean attemptedStart = false;
        boolean rendererReturned = false;
        try {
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
            // The native startReplay(true,false) would otherwise show a prompt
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
            Object timeline = timelines.get(preset);
            int expectedFrames = validateTimeline(timelineClass, timeline, duration, fps, watch);
            checkCancel(watch);

            // Native GUI render queue uses (checkCompatibility=true, async=false).
            // Check again immediately before calling; the API would close an
            // already-open replay itself if called indiscriminately.
            if (invoke(getHandler, replayMod) != null || world.get(mc) != null || Boolean.TRUE.equals(invoke(integrated, mc))
                    || !isMainMenu(field(mc.getClass(), "currentScreen", "field_71462_r").get(mc))) {
                throw new IOException("Client left the idle main menu");
            }
            attemptedStart = true;
            try {
                ownedHandler = invoke(replayModClass.getMethod("startReplay", replayFileClass, boolean.class, boolean.class),
                        replayMod, replayFile, true, false);
            } catch (Exception e) {
                // The upstream constructor opens its embedded network channel
                // before assigning getReplayHandler(); a partial start is not
                // safe to continue batching, even if world is still null.
                healthy = false;
                throw new IOException("Replay failed to open completely; restart client before continuing", e);
            }
            if (ownedHandler == null) throw new IOException("ReplayMod declined opening the staged replay");
            if (invoke(getHandler, replayMod) != ownedHandler) throw new IOException("Replay ownership was lost");
            Object sender = invoke(handlerClass.getMethod("getReplaySender"), ownedHandler);
            Method send = senderClass.getMethod("sendPacketsTill", int.class);
            // Same synchronous world initialization as native GuiRenderQueue.
            // Bound the scan to the archive duration and a reasonable startup
            // budget. Most usable recordings load the world in under a second.
            final int primeLimit = Math.min(duration, 120_000);
            final long startNanos = System.nanoTime();
            int replayMs = Math.min(1000, primeLimit);
            Method camera = handlerClass.getMethod("getCameraEntity");
            while (world.get(mc) == null || invoke(camera, ownedHandler) == null) {
                checkCancel(watch);
                invoke(send, sender, replayMs);
                if (world.get(mc) != null && invoke(camera, ownedHandler) != null) break;
                if (replayMs >= primeLimit || System.nanoTime() - startNanos > 120_000_000_000L) {
                    throw new IOException("Replay did not load a world/player in the startup window");
                }
                replayMs = Math.min(replayMs + 1000, primeLimit);
            }
            checkCancel(watch);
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
            watch.progress(done, total);
        } catch (Exception e) {
            pending = e;
        } finally {
            active = null;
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
            try {
                Object current = invoke(getHandler, replayMod);
                if (ownedHandler != null && current == ownedHandler) {
                    invoke(handlerClass.getMethod("endReplay"), ownedHandler);
                } else if (ownedHandler == null && replayFile != null && current == null) {
                    // Start may have thrown during constructor side effects.
                    // The archive is still ours; close it, never stop an
                    // unrelated handler discovered in the client.
                    invoke(replayFileClass.getMethod("close"), replayFile);
                }
                if (attemptedStart && invoke(getHandler, replayMod) != null) {
                    healthy = false;
                    pending = append(pending, new IOException("Replay cleanup incomplete; restart the client"));
                }
                if (world.get(mc) != null || Boolean.TRUE.equals(invoke(integrated, mc))) {
                    healthy = false;
                    pending = append(pending, new IOException("A replay world remains loaded; restart the client"));
                }
                if (attemptedStart && world.get(mc) == null && !Boolean.TRUE.equals(invoke(integrated, mc))
                        && invoke(getHandler, replayMod) == null) {
                    // endReplay normally displays null -> native main menu. A
                    // custom menu was present before the replay; restore it.
                    invoke(display, mc, previousScreen);
                }
            } catch (Exception e) {
                healthy = false;
                pending = append(pending, e);
            }
            try { snapshot.restore(); }
            catch (Exception e) { healthy = false; pending = append(pending, e); }
        }
        if (pending != null) throw pending;
    }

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
        Object position = invoke(getProperty, timeline, "camera:position");
        Object rotation = invoke(getProperty, timeline, "camera:rotation");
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
        final Object[] categories;
        final float[] levels;
        final Method getLevel, setLevel;
        ClientSnapshot(Object mc) throws Exception {
            settings = field(mc.getClass(), "gameSettings", "field_71474_y").get(mc);
            debug = field(settings.getClass(), "showDebugInfo", "field_74330_P");
            debugValue = debug.getBoolean(settings);
            Class<?> category = cls("net.minecraft.client.audio.SoundCategory");
            categories = category.getEnumConstants();
            levels = new float[categories.length];
            getLevel = method(settings.getClass(), category, "getSoundLevel", "func_151438_a");
            setLevel = method(settings.getClass(), new Class<?>[] {category, float.class}, "setSoundLevel", "func_151439_a");
            for (int i = 0; i < levels.length; i++) levels[i] = ((Number) invoke(getLevel, settings, categories[i])).floatValue();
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
