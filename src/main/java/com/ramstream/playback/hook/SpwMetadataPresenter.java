package com.ramstream.playback.hook;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipFile;

/**
 * SPW 1.20.0 原生歌词与封面注入器（对齐社区开源实现 spw-navidrome-plugin）。
 * 通过只读字节码与 Kotlin Metadata 定位宿主 `lyricsEmitter` / `LyricsDocument` / `SplDecoder`
 * 及 `RefCountedImageBitmap` 封面链路，避免硬编码易变的混淆方法名。
 */
public final class SpwMetadataPresenter {

    private static final Logger LOGGER = Logger.getLogger(SpwMetadataPresenter.class.getName());

    private static final String SERVICE_CLASS = "com.xuncorp.voxzen.service.PlaybackService";
    private static final String CONTROLLER_CLASS = "com.xuncorp.voxzen.service.PlaybackController";
    private static final String MONITOR_CLASS = "com.xuncorp.voxzen.service.PlaybackMonitor";
    private static final String MONITOR_KT_CLASS = "com.xuncorp.voxzen.service.PlaybackMonitorKt";
    private static final String OWNER_CLASS = "com.xuncorp.voxzen.image.RefCountedImageBitmap";
    private static final String CACHE_KT_CLASS = "com.xuncorp.voxzen.image.ScaledImageBitmapCacheKt";
    private static final String IMAGE_UTIL_CLASS = "com.xuncorp.voxzen.util.ImageBitmapUtil";
    private static final String SKIA_ASSET_CLASS = "androidx.compose.ui.graphics.SkiaImageAsset_skikoKt";
    private static final String COMPOSE_IMAGE_CLASS = "androidx.compose.ui.graphics.ImageBitmap";
    private static final String SKIA_BITMAP_CLASS = "org.jetbrains.skia.Bitmap";
    private static final String LYRICS_DOC_ORIG = "com.xuncorp.spc.lyrics.LyricsDocument";
    private static final String SPL_DECODER_ORIG = "com.xuncorp.spc.lyrics.spl.SplDecoder";

    private final ClassLoader loader;
    private final Object lock = new Object();

    private volatile boolean initialized;
    private volatile boolean unavailable;

    private Object service;
    private Field controllerServiceField;
    private Field emitterField;
    private Field imageOwnerField;
    private Object imageLock;
    private Object monitor;
    private Object scaledCache;
    private Class<?> ownerType;
    private Class<?> monitorType;
    private Method sourceChangedMethod;
    private Method updateImageMethod;
    private Method decodeImageMethod;
    private Object imageUtilInstance;
    private Method asSkiaBitmapMethod;
    private Class<?> skiaBitmapType;

    private Method lyricsEmptyMethod;
    private Method lyricsParseMethod;
    private Method emitterStopMethod;
    private Method emitterSetMethod;
    private Method emitterRefreshMethod;
    private Method monitorUpdateLyricsMethod;

    private Object ownedCover;
    private Object ownedLyrics;

    public SpwMetadataPresenter(ClassLoader loader) {
        this.loader = loader;
    }

    public boolean publish(byte[] coverBytes, String lyricsText) {
        if (unavailable) {
            return false;
        }
        try {
            ensureInitialized();
        } catch (Throwable ex) {
            unavailable = true;
            logDiag("INIT_FAIL " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            LOGGER.log(Level.WARNING, "SpwMetadataPresenter unavailable on this SPW build", ex);
            return false;
        }
        if (!initialized) {
            logDiag("INIT_DEFERRED service=null");
            return false;
        }
        boolean appliedAny = false;
        int coverLen = coverBytes == null ? 0 : coverBytes.length;
        int lyricsLen = lyricsText == null ? 0 : lyricsText.length();
        if (coverLen > 0) {
            try {
                applyCover(coverBytes);
                appliedAny = true;
            } catch (Throwable ex) {
                logDiag("COVER_FAIL len=" + coverLen + " " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                LOGGER.log(Level.FINE, "Failed to apply cover to SPW", ex);
            }
        }
        try {
            applyLyrics(lyricsText);
            appliedAny = true;
            logDiag("APPLY_OK coverLen=" + coverLen + " lyricsLen=" + lyricsLen);
        } catch (Throwable ex) {
            logDiag("LYRICS_FAIL len=" + lyricsLen + " " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            LOGGER.log(Level.FINE, "Failed to apply lyrics to SPW", ex);
        }
        return appliedAny;
    }

    public static void logDiag(String message) {
        try {
            Path logPath = Path.of(System.getProperty("user.home"), ".spw-ramstream", "metadata.log");
            Files.createDirectories(logPath.getParent());
            String line = java.time.Instant.now() + " " + message + "\n";
            Files.writeString(
                    logPath,
                    line,
                    java.nio.charset.StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ignored) {
        }
    }

    public void clearOwned() {
        if (!initialized) {
            return;
        }
        synchronized (lock) {
            try {
                synchronized (imageLock) {
                    if (ownedCover != null && imageOwnerField.get(service) == ownedCover) {
                        imageOwnerField.set(service, null);
                        sourceChangedMethod.invoke(scaledCache, new Object[] {null});
                        updateImageMethod.invoke(null, monitor, null);
                        if (ownedCover instanceof AutoCloseable c) {
                            c.close();
                        }
                    }
                    ownedCover = null;
                }
            } catch (Throwable ignored) {
            }
            try {
                if (ownedLyrics != null) {
                    Object flow = monitorType.getMethod("getLyricsDocument").invoke(monitor);
                    Object current = loadHost("kotlinx.coroutines.flow.StateFlow").getMethod("getValue").invoke(flow);
                    if (current == ownedLyrics) {
                        applyLyrics(null);
                    }
                    ownedLyrics = null;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void applyCover(byte[] coverBytes) throws Exception {
        Object image = decodeImageMethod.invoke(imageUtilInstance, coverBytes, 1024, 1024, false);
        if (image == null) {
            return;
        }
        Object skiaBitmap = asSkiaBitmapMethod.invoke(null, image);
        Object newOwner = ownerType.getConstructor(skiaBitmapType).newInstance(skiaBitmap);
        synchronized (lock) {
            synchronized (imageLock) {
                Object previous = imageOwnerField.get(service);
                imageOwnerField.set(service, newOwner);
                ownedCover = newOwner;
                sourceChangedMethod.invoke(scaledCache, newOwner);
                updateImageMethod.invoke(null, monitor, newOwner);
                if (previous != null && previous != newOwner && previous instanceof AutoCloseable c) {
                    try {
                        c.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private void applyLyrics(String rawLyrics) throws Exception {
        Object parsed = (rawLyrics == null || rawLyrics.isBlank())
                ? lyricsEmptyMethod.invoke(null)
                : lyricsParseMethod.invoke(null, rawLyrics);
        synchronized (lock) {
            Object emitter = emitterField.get(service);
            emitterStopMethod.invoke(emitter);
            monitorUpdateLyricsMethod.invoke(monitor, parsed);
            emitterSetMethod.invoke(emitter, parsed);
            emitterRefreshMethod.invoke(null, emitter);
            ownedLyrics = parsed;
        }
    }

    private void ensureInitialized() throws Exception {
        if (initialized) {
            return;
        }
        synchronized (lock) {
            if (initialized) {
                return;
            }
            Class<?> controllerClass = loadHost(CONTROLLER_CLASS);
            controllerServiceField = controllerClass.getDeclaredField("service");
            controllerServiceField.trySetAccessible();
            Object svc = controllerServiceField.get(null);
            if (svc == null) {
                return; // PlaybackService 尚未启动，稍后重试
            }
            this.service = svc;
            Class<?> serviceClass = svc.getClass();

            Map<String, String> metadataIndex = buildMetadataIndex(serviceClass);
            Class<?> docType = resolveByOriginalName(LYRICS_DOC_ORIG, metadataIndex);
            Class<?> parserType = resolveByOriginalName(SPL_DECODER_ORIG, metadataIndex);

            lyricsEmptyMethod = uniqueMethod(
                    docType,
                    m -> Modifier.isStatic(m.getModifiers())
                            && m.getParameterCount() == 0
                            && m.getReturnType() == docType,
                    "LyricsDocument.empty");
            lyricsParseMethod = uniqueMethod(
                    parserType,
                    m -> Modifier.isStatic(m.getModifiers())
                            && Arrays.equals(m.getParameterTypes(), new Class<?>[] {String.class})
                            && m.getReturnType() == docType,
                    "SplDecoder.decode");

            emitterField = serviceClass.getDeclaredField("lyricsEmitter");
            emitterField.trySetAccessible();
            Class<?> emitterType = emitterField.getType();
            emitterSetMethod = uniqueMethod(
                    emitterType,
                    m -> !Modifier.isStatic(m.getModifiers())
                            && Arrays.equals(m.getParameterTypes(), new Class<?>[] {docType})
                            && m.getReturnType() == void.class,
                    "lyricsEmitter.set");

            MiniClassFile cf = MiniClassFile.read(emitterType);
            String emitterInternal = emitterType.getName().replace('.', '/');
            List<MemberRef> setterCalls = cf.method(emitterSetMethod).instructions.stream()
                    .filter(i -> i.opcode == 183 && i.member != null && emitterInternal.equals(i.member.owner))
                    .map(i -> i.member)
                    .toList();
            if (setterCalls.size() != 1) {
                throw new IllegalStateException("Expected unique setter target in lyricsEmitter, got " + setterCalls.size());
            }
            MemberRef tick = setterCalls.get(0);

            List<Method> stops = new ArrayList<>();
            List<Method> refreshes = new ArrayList<>();
            for (Method m : emitterType.getDeclaredMethods()) {
                if (m.getReturnType() != void.class) {
                    continue;
                }
                List<Insn> insns = cf.method(m).instructions;
                if (!Modifier.isStatic(m.getModifiers())
                        && Modifier.isPublic(m.getModifiers())
                        && m.getParameterCount() == 0
                        && insns.stream().anyMatch(i ->
                                i.member != null
                                        && "kotlinx/coroutines/Job$DefaultImpls".equals(i.member.owner)
                                        && "cancel$default".equals(i.member.name))) {
                    stops.add(m);
                }
                if (Modifier.isStatic(m.getModifiers())
                        && Arrays.equals(m.getParameterTypes(), new Class<?>[] {emitterType})
                        && insns.stream().anyMatch(i -> tick.equals(i.member))) {
                    refreshes.add(m);
                }
            }
            if (stops.size() != 1 || refreshes.size() != 1) {
                throw new IllegalStateException(
                        "Cannot uniquely resolve lyricsEmitter stop/refresh: " + stops.size() + "/" + refreshes.size());
            }
            emitterStopMethod = stops.get(0);
            emitterRefreshMethod = refreshes.get(0);
            emitterStopMethod.trySetAccessible();
            emitterRefreshMethod.trySetAccessible();

            monitorType = loadHost(MONITOR_CLASS);
            monitor = monitorType.getField("INSTANCE").get(null);
            monitorUpdateLyricsMethod = monitorType.getMethod("updateLyricsDocument$Voxzen_composeApp", docType);

            ownerType = loadHost(OWNER_CLASS);
            scaledCache = loadHost(CACHE_KT_CLASS).getMethod("getSharedScaledImageBitmapCache").invoke(null);
            sourceChangedMethod = scaledCache.getClass().getMethod("onSourceChanged", ownerType);
            updateImageMethod = loadHost(MONITOR_KT_CLASS).getMethod("updateImageBitmap", monitorType, ownerType);
            imageOwnerField = serviceClass.getDeclaredField("imageBitmapOwner");
            imageOwnerField.trySetAccessible();
            Field lockField = serviceClass.getDeclaredField("imageBitmapOwnerLock");
            lockField.trySetAccessible();
            imageLock = lockField.get(svc);

            Class<?> imageUtilClass = loadHost(IMAGE_UTIL_CLASS);
            imageUtilInstance = imageUtilClass.getField("INSTANCE").get(null);
            decodeImageMethod = imageUtilClass.getMethod(
                    "decodeToExactSize", byte[].class, int.class, int.class, boolean.class);
            asSkiaBitmapMethod = loadHost(SKIA_ASSET_CLASS)
                    .getMethod("asSkiaBitmap", loadHost(COMPOSE_IMAGE_CLASS));
            skiaBitmapType = loadHost(SKIA_BITMAP_CLASS);

            initialized = true;
            logDiag("INIT_OK emitter=" + emitterType.getName() + " doc=" + docType.getName());
            LOGGER.info("SpwMetadataPresenter initialized for SPW native lyrics & covers");
        }
    }

    private Class<?> loadHost(String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    private Class<?> resolveByOriginalName(String originalName, Map<String, String> metadataIndex)
            throws ClassNotFoundException {
        try {
            return loadHost(originalName);
        } catch (ClassNotFoundException ignored) {
            String descriptor = "L" + originalName.replace('.', '/') + ";";
            String actual = metadataIndex.get(descriptor);
            if (actual != null) {
                return loadHost(actual);
            }
            throw ignored;
        }
    }

    private static Map<String, String> buildMetadataIndex(Class<?> anchor) {
        Map<String, String> map = new HashMap<>();
        try {
            Path location = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (Files.isDirectory(location)) {
                try (var stream = Files.walk(location)) {
                    for (Path p : stream.filter(f -> f.toString().endsWith(".class")).toList()) {
                        indexEntry(map, Files.readAllBytes(p));
                    }
                }
            } else if (Files.isRegularFile(location)) {
                try (ZipFile zip = new ZipFile(location.toFile())) {
                    var entries = zip.entries();
                    while (entries.hasMoreElements()) {
                        var e = entries.nextElement();
                        String n = e.getName();
                        if (!n.endsWith(".class") || n.startsWith("META-INF/")) {
                            continue;
                        }
                        try (InputStream in = zip.getInputStream(e)) {
                            indexEntry(map, in.readAllBytes());
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private static void indexEntry(Map<String, String> map, byte[] bytes) {
        try {
            MiniClassFile cf = MiniClassFile.metadataOnly(bytes);
            if (cf.metadataKind == 1 && !cf.metadataStrings.isEmpty()) {
                map.putIfAbsent(cf.metadataStrings.get(0), cf.name.replace('/', '.'));
            }
        } catch (Exception ignored) {
        }
    }

    private static Method uniqueMethod(
            Class<?> owner, java.util.function.Predicate<Method> predicate, String label) {
        List<Method> matches = Arrays.stream(owner.getDeclaredMethods()).filter(predicate).toList();
        if (matches.size() != 1) {
            throw new IllegalStateException("Expected unique method for " + label + ", found " + matches.size());
        }
        Method m = matches.get(0);
        m.trySetAccessible();
        return m;
    }

    // ---- 轻量只读 ClassFile 解析器（仅服务于 LyricsEmitter & Kotlin Metadata） ----

    private record MemberRef(String owner, String name, String descriptor) {}

    private record Insn(int opcode, MemberRef member) {}

    private record MemberInfo(String name, String descriptor, List<Insn> instructions) {}

    private static final class MiniClassFile {
        private final boolean includeCode;
        private final Object[] pool;
        private final int[] tags;
        final String name;
        final List<MemberInfo> methods = new ArrayList<>();
        List<String> metadataStrings = List.of();
        int metadataKind;

        static MiniClassFile read(Class<?> type) throws IOException {
            String res = "/" + type.getName().replace('.', '/') + ".class";
            try (InputStream in = type.getResourceAsStream(res)) {
                if (in == null) {
                    throw new IOException("Missing resource: " + res);
                }
                return new MiniClassFile(in.readAllBytes(), true);
            }
        }

        static MiniClassFile metadataOnly(byte[] bytes) throws IOException {
            return new MiniClassFile(bytes, false);
        }

        MemberInfo method(Method m) {
            String desc = MethodType.methodType(m.getReturnType(), m.getParameterTypes()).descriptorString();
            return methods.stream()
                    .filter(mi -> mi.name.equals(m.getName()) && mi.descriptor.equals(desc))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Bytecode missing for " + m.getName()));
        }

        private MiniClassFile(byte[] bytes, boolean includeCode) throws IOException {
            this.includeCode = includeCode;
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            if (in.readInt() != 0xcafebabe) {
                throw new IOException("Invalid class magic");
            }
            in.readUnsignedShort();
            in.readUnsignedShort();
            int count = in.readUnsignedShort();
            pool = new Object[count];
            tags = new int[count];
            for (int i = 1; i < count; i++) {
                int tag = in.readUnsignedByte();
                tags[i] = tag;
                switch (tag) {
                    case 1 -> pool[i] = in.readUTF();
                    case 3 -> pool[i] = in.readInt();
                    case 4 -> pool[i] = in.readFloat();
                    case 5 -> {
                        pool[i] = in.readLong();
                        i++;
                    }
                    case 6 -> {
                        pool[i] = in.readDouble();
                        i++;
                    }
                    case 7, 8, 16, 19, 20 -> pool[i] = in.readUnsignedShort();
                    case 9, 10, 11, 12, 17, 18 ->
                            pool[i] = new int[] {in.readUnsignedShort(), in.readUnsignedShort()};
                    case 15 -> pool[i] = new int[] {in.readUnsignedByte(), in.readUnsignedShort()};
                    default -> throw new IOException("Unsupported CP tag: " + tag);
                }
            }
            in.readUnsignedShort();
            name = className(in.readUnsignedShort());
            in.readUnsignedShort();
            for (int n = in.readUnsignedShort(); n > 0; n--) {
                in.readUnsignedShort();
            }
            readMembers(in, false);
            readMembers(in, true);
            for (int n = in.readUnsignedShort(); n > 0; n--) {
                String attr = utf(in.readUnsignedShort());
                byte[] data = in.readNBytes(in.readInt());
                if ("RuntimeVisibleAnnotations".equals(attr)) {
                    readAnnotations(data);
                }
            }
        }

        private void readMembers(DataInputStream in, boolean isMethod) throws IOException {
            for (int n = in.readUnsignedShort(); n > 0; n--) {
                in.readUnsignedShort();
                String memberName = utf(in.readUnsignedShort());
                String desc = utf(in.readUnsignedShort());
                List<Insn> code = List.of();
                for (int a = in.readUnsignedShort(); a > 0; a--) {
                    String attr = utf(in.readUnsignedShort());
                    byte[] data = in.readNBytes(in.readInt());
                    if (isMethod && includeCode && "Code".equals(attr)) {
                        DataInputStream c = new DataInputStream(new ByteArrayInputStream(data));
                        c.readUnsignedShort();
                        c.readUnsignedShort();
                        code = parseInsns(c.readNBytes(c.readInt()));
                    }
                }
                if (isMethod) {
                    methods.add(new MemberInfo(memberName, desc, code));
                }
            }
        }

        private String utf(int idx) {
            return (String) pool[idx];
        }

        private String className(int idx) {
            return utf((Integer) pool[idx]);
        }

        private MemberRef memberRef(int idx) {
            int[] ref = (int[]) pool[idx];
            int[] nt = (int[]) pool[ref[1]];
            return new MemberRef(className(ref[0]), utf(nt[0]), utf(nt[1]));
        }

        private Object constant(int idx) {
            return tags[idx] == 8 ? utf((Integer) pool[idx]) : pool[idx];
        }

        private List<Insn> parseInsns(byte[] code) throws IOException {
            List<Insn> out = new ArrayList<>();
            for (int p = 0; p < code.length; ) {
                int op = code[p++] & 255;
                MemberRef ref = null;
                switch (op) {
                    case 18, 16, 21, 22, 23, 24, 25, 54, 55, 56, 57, 58, 169, 188 -> p += 1;
                    case 19, 20, 17, 132, 153, 154, 155, 156, 157, 158, 159, 160, 161, 162, 163,
                            164, 165, 166, 167, 168, 198, 199, 187, 189, 192, 193 -> p += 2;
                    case 197 -> p += 3;
                    case 186, 200, 201 -> p += 4;
                    case 178, 179, 180, 181, 182, 183, 184 -> {
                        ref = memberRef(u2(code, p));
                        p += 2;
                    }
                    case 185 -> {
                        ref = memberRef(u2(code, p));
                        p += 4;
                    }
                    case 196 -> {
                        int wide = code[p++] & 255;
                        p += wide == 132 ? 4 : 2;
                    }
                    case 170 -> {
                        p = (p + 3) & ~3;
                        int low = i4(code, p + 4);
                        int high = i4(code, p + 8);
                        p += 12 + (high - low + 1) * 4;
                    }
                    case 171 -> {
                        p = (p + 3) & ~3;
                        int pairs = i4(code, p + 4);
                        p += 8 + pairs * 8;
                    }
                    default -> {
                    }
                }
                if (ref != null) {
                    out.add(new Insn(op, ref));
                }
            }
            return out;
        }

        private void readAnnotations(byte[] bytes) throws IOException {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            for (int n = in.readUnsignedShort(); n > 0; n--) {
                String ann = utf(in.readUnsignedShort());
                int count = in.readUnsignedShort();
                List<String> d2 = List.of();
                int k = 1;
                for (int a = 0; a < count; a++) {
                    String key = utf(in.readUnsignedShort());
                    Object val = readAnnValue(in);
                    if ("d2".equals(key) && val instanceof List<?> list) {
                        d2 = list.stream().filter(String.class::isInstance).map(String.class::cast).toList();
                    } else if ("k".equals(key) && val instanceof Integer i) {
                        k = i;
                    }
                }
                if ("Lkotlin/Metadata;".equals(ann)) {
                    metadataStrings = d2;
                    metadataKind = k;
                }
            }
        }

        private Object readAnnValue(DataInputStream in) throws IOException {
            return switch (in.readUnsignedByte()) {
                case 'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's' -> constant(in.readUnsignedShort());
                case 'e' -> {
                    in.readUnsignedShort();
                    yield utf(in.readUnsignedShort());
                }
                case 'c' -> utf(in.readUnsignedShort());
                case '@' -> {
                    in.readUnsignedShort();
                    for (int n = in.readUnsignedShort(); n > 0; n--) {
                        in.readUnsignedShort();
                        readAnnValue(in);
                    }
                    yield null;
                }
                case '[' -> {
                    List<Object> list = new ArrayList<>();
                    for (int n = in.readUnsignedShort(); n > 0; n--) {
                        list.add(readAnnValue(in));
                    }
                    yield list;
                }
                default -> throw new IOException("Unsupported annotation tag");
            };
        }

        private static int u2(byte[] b, int p) {
            return ((b[p] & 255) << 8) | (b[p + 1] & 255);
        }

        private static int i4(byte[] b, int p) {
            return (u2(b, p) << 16) | u2(b, p + 2);
        }
    }
}
