package net.slavus.spaas.nativeimage;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import net.slavus.spaas.NativeReflection;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

/**
 * Statička slika tipova koje Jackson u native imageu čita ili piše refleksijom: dohvatljivost kroz komponente recorda,
 * polja i generike, i (ASM) vrijednosti koje kod stavlja u {@code Map}/{@code Response} ili predaje Jacksonu.
 *
 * <p>Slijepe točke (to pokriva tek {@code NativeImageSmokeIT} na pravom imageu):
 * <ul>
 *   <li>vrijednost koja u mapu stigne kroz parametar metode, polje instance, lambdu ili stream
 *       ({@code list.stream().map(...).toList()}) se ne prati; prate se lokalne varijable, cast i {@code java.util}
 *       tvornice;</li>
 *   <li>tip deklariran kao {@code Object}, nezapečaćeno sučelje ili apstraktna klasa: stvarni podtip se ne zna
 *       ({@link Reach#opaque} ih skuplja, a test traži da ih nema);</li>
 *   <li>Jackson čitanje kroz omotač čije ime nije u {@link #READ_NAMES};</li>
 *   <li>getteri bez polja i {@code @JsonValue}/{@code @JsonCreator} metode koje vraćaju druge tipove.</li>
 * </ul>
 */
final class JsonTypeScan {

    static final String PKG = "net.slavus.spaas.";
    private static final String REGISTER = "Lio/quarkus/runtime/annotations/RegisterForReflection;";

    private JsonTypeScan() {}

    /** Svi tipovi iz {@code net.slavus.spaas} dohvatljivi iz korijena, s putom do prvog nalaska. */
    static final class Reach {
        final Map<Class<?>, String> found = new LinkedHashMap<>();
        /** Nezapečaćena sučelja i apstraktne klase iz spaasa: podtip koji Jackson zapravo piše ostaje nepoznat. */
        final Map<Class<?>, String> opaque = new LinkedHashMap<>();

        void root(Type t, String path) {
            walk(t, path, 0);
        }

        private void walk(Type t, String path, int depth) {
            if (t == null || depth > 30) return;
            switch (t) {
                case Class<?> c when c.isArray() -> walk(c.getComponentType(), path, depth + 1);
                case Class<?> c -> {
                    if (!c.getName().startsWith(PKG) || found.containsKey(c)) return;
                    found.put(c, path);
                    if (c.isRecord()) {
                        for (RecordComponent rc : c.getRecordComponents()) {
                            walk(rc.getGenericType(), path + "." + rc.getName(), depth + 1);
                        }
                    } else if (c.isInterface() || (java.lang.reflect.Modifier.isAbstract(c.getModifiers())
                            && !c.isEnum())) {
                        if (!c.isSealed()) opaque.put(c, path);
                        if (c.isSealed()) {
                            for (Class<?> sub : c.getPermittedSubclasses()) {
                                walk(sub, path + " ⊃ " + sub.getSimpleName(), depth + 1);
                            }
                        }
                    } else if (!c.isEnum()) {
                        for (Field f : c.getDeclaredFields()) {
                            int m = f.getModifiers();
                            if (!Modifier.isStatic(m) && !Modifier.isTransient(m) && !f.isSynthetic()) {
                                walk(f.getGenericType(), path + "." + f.getName(), depth + 1);
                            }
                        }
                    }
                }
                case ParameterizedType p -> {
                    walk(p.getRawType(), path, depth + 1);
                    for (Type a : p.getActualTypeArguments()) walk(a, path + "<>", depth + 1);
                }
                case WildcardType w -> Arrays.stream(w.getUpperBounds()).forEach(b -> walk(b, path, depth + 1));
                case GenericArrayType g -> walk(g.getGenericComponentType(), path, depth + 1);
                default -> { /* TypeVariable: bez konkretnog tipa */ }
            }
        }
    }

    /** Sve klase iz {@code target/classes/net/slavus/spaas}. */
    static List<Class<?>> allClasses() {
        Path root = classesRoot();
        List<Class<?>> out = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root.resolve("net/slavus/spaas"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
                String name = root.relativize(f).toString().replace('/', '.').replace('\\', '.');
                out.add(load(name.substring(0, name.length() - ".class".length())));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static Path classesRoot() {
        try {
            Path root = Path.of(NativeReflection.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            // failsafe (IT) stavlja na classpath jar projekta, a ne target/classes
            return Files.isRegularFile(root) ? java.nio.file.FileSystems.newFileSystem(root).getPath("/") : root;
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Class<?> load(String name) {
        try {
            return Class.forName(name, false, JsonTypeScan.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(name, e);
        }
    }

    static ClassNode node(Class<?> c) {
        try (InputStream in = c.getClassLoader().getResourceAsStream(c.getName().replace('.', '/') + ".class")) {
            ClassNode cn = new ClassNode();
            new ClassReader(in).accept(cn, ClassReader.SKIP_FRAMES);
            return cn;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Registrirano za refleksiju: {@code targets} i {@code classNames} s {@link NativeReflection} i klase s vlastitim
     * {@code @RegisterForReflection} (samo one same; ugniježđeni tipovi moraju biti navedeni izričito).
     */
    static Set<Class<?>> registered(List<Class<?>> all) {
        Set<Class<?>> out = new LinkedHashSet<>();
        for (Class<?> c : all) {
            for (AnnotationNode a : annotations(node(c))) {
                if (!REGISTER.equals(a.desc)) continue;
                boolean explicit = false;
                for (int i = 0; a.values != null && i < a.values.size(); i += 2) {
                    String key = (String) a.values.get(i);
                    Object v = a.values.get(i + 1);
                    if ("targets".equals(key)) {
                        explicit = true;
                        for (Object t : (List<?>) v) out.add(load(((org.objectweb.asm.Type) t).getClassName()));
                    } else if ("classNames".equals(key)) {
                        explicit = true;
                        for (Object n : (List<?>) v) {
                            try {
                                out.add(Class.forName((String) n, false, JsonTypeScan.class.getClassLoader()));
                            } catch (ClassNotFoundException e) {
                                throw new AssertionError("@RegisterForReflection na " + c.getName()
                                        + " navodi nepostojeću klasu " + n, e);
                            }
                        }
                    }
                }
                if (!explicit) out.add(c);
            }
        }
        return out;
    }

    private static List<AnnotationNode> annotations(ClassNode cn) {
        List<AnnotationNode> out = new ArrayList<>();
        if (cn.visibleAnnotations != null) out.addAll(cn.visibleAnnotations);
        if (cn.invisibleAnnotations != null) out.addAll(cn.invisibleAnnotations);
        return out;
    }

    /** Korijen: generički tip i opis mjesta gdje se pojavljuje. */
    record Root(Type type, String path) {}

    /** Poziv u kojem su argumenti vrijednosti koje postaju JSON (ili YAML). */
    @FunctionalInterface
    interface Sink extends Predicate<MethodInsnNode> {}

    /** {@code Map.of}, {@code put}, {@code Response.ok}, {@code entity}: vrijednosti odgovora koje resurs gradi sam. */
    static final Sink RESPONSE_VALUES = m ->
            (m.owner.startsWith("java/util/") && Set.of("of", "put", "putIfAbsent", "entry", "ofEntries")
                    .contains(m.name))
            || (m.owner.startsWith("jakarta/ws/rs/core/Response") && Set.of("ok", "entity").contains(m.name))
            || (m.owner.startsWith("org/jboss/resteasy/reactive/RestResponse") && Set.of("ok", "entity")
                    .contains(m.name));

    /** Jackson piše: {@code writeValueAsString} i sl., i omotači repoa ({@code RepoYaml.write}...). */
    static final Sink JACKSON_WRITES = m ->
            (m.owner.startsWith("com/fasterxml/jackson/") && Set.of("writeValueAsString", "writeValueAsBytes",
                    "writeValue", "valueToTree").contains(m.name))
            || (m.owner.startsWith("net/slavus/spaas/") && m.name.equals("write")
                    && m.desc.startsWith("(Ljava/lang/Object;)"));

    /** Imena metoda koje uz {@code Class} argument čitaju JSON/YAML u taj tip (Jackson ili omotač u spaasu). */
    static final Set<String> READ_NAMES = Set.of("readValue", "convertValue", "treeToValue", "readerFor", "forType",
            "read", "readStrict", "readJson", "parse", "fromJson");

    /** Vrijednosti predane u poziv koji zadovoljava {@code sink}, u svim metodama klase. */
    static List<Root> sinkValues(Class<?> c, Sink sink) {
        List<Root> out = new ArrayList<>();
        ClassNode cn = node(c);
        for (MethodNode mn : cn.methods) {
            Frame<SourceValue>[] frames = frames(cn, mn);
            if (frames == null) continue;
            AbstractInsnNode[] insns = mn.instructions.toArray();
            for (int i = 0; i < insns.length; i++) {
                if (!(insns[i] instanceof MethodInsnNode m) || !sink.test(m) || frames[i] == null) continue;
                Frame<SourceValue> f = frames[i];
                int n = org.objectweb.asm.Type.getArgumentTypes(m.desc).length;
                for (int k = f.getStackSize() - n; k < f.getStackSize(); k++) {
                    collect(f.getStack(k), mn, frames, c.getSimpleName() + "#" + mn.name, out, new HashSet<>());
                }
            }
        }
        return out;
    }

    /** {@code X.class} predan metodi koja čita u taj tip (vidi {@link #READ_NAMES}). */
    static List<Root> readTargets(Class<?> c) {
        List<Root> out = new ArrayList<>();
        ClassNode cn = node(c);
        for (MethodNode mn : cn.methods) {
            Frame<SourceValue>[] frames = frames(cn, mn);
            if (frames == null) continue;
            AbstractInsnNode[] insns = mn.instructions.toArray();
            for (int i = 0; i < insns.length; i++) {
                if (!(insns[i] instanceof MethodInsnNode m) || frames[i] == null || !READ_NAMES.contains(m.name)
                        || !(m.owner.startsWith("com/fasterxml/jackson/") || m.owner.startsWith("net/slavus/spaas/"))) {
                    continue;
                }
                Frame<SourceValue> f = frames[i];
                int n = org.objectweb.asm.Type.getArgumentTypes(m.desc).length;
                for (int k = f.getStackSize() - n; k < f.getStackSize(); k++) {
                    for (AbstractInsnNode src : f.getStack(k).insns) {
                        if (src instanceof LdcInsnNode ldc && ldc.cst instanceof org.objectweb.asm.Type t
                                && t.getSort() == org.objectweb.asm.Type.OBJECT) {
                            out.add(new Root(load(t.getClassName()), c.getSimpleName() + "#" + mn.name + " → "
                                    + m.name + "(" + t.getClassName().substring(t.getClassName().lastIndexOf('.') + 1)
                                    + ".class)"));
                        }
                    }
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Frame<SourceValue>[] frames(ClassNode cn, MethodNode mn) {
        if ((mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return null;
        try {
            return new Analyzer<>(new SourceInterpreter()).analyze(cn.name, mn);
        } catch (AnalyzerException e) {
            throw new IllegalStateException(cn.name + "#" + mn.name, e);
        }
    }

    /** Prati izvor vrijednosti kroz lokalne varijable, cast i {@code java.util} tvornice do tipa iz spaasa. */
    private static void collect(SourceValue v, MethodNode mn, Frame<SourceValue>[] frames, String where,
            List<Root> out, Set<AbstractInsnNode> seen) {
        for (AbstractInsnNode src : v.insns) {
            if (!seen.add(src)) continue;
            int idx = mn.instructions.indexOf(src);
            Frame<SourceValue> f = frames[idx];
            switch (src) {
                case MethodInsnNode call when call.owner.startsWith("net/slavus/spaas/")
                        && !call.name.equals("<init>") -> {
                    Method target = resolve(call);
                    if (target != null) {
                        out.add(new Root(target.getGenericReturnType(), where + " → "
                                + target.getDeclaringClass().getSimpleName() + "." + call.name + "()"));
                    }
                }
                case MethodInsnNode call when call.owner.startsWith("java/util/") && f != null -> {
                    // List.of(x), Optional.of(x), Map.entry(k, v)...: vrijednosti unutar kolekcije
                    int n = org.objectweb.asm.Type.getArgumentTypes(call.desc).length;
                    for (int k = f.getStackSize() - n; k < f.getStackSize(); k++) {
                        collect(f.getStack(k), mn, frames, where, out, seen);
                    }
                }
                case TypeInsnNode t when t.getOpcode() == Opcodes.NEW || t.getOpcode() == Opcodes.ANEWARRAY -> {
                    String name = org.objectweb.asm.Type.getObjectType(t.desc).getClassName();
                    if (name.startsWith(PKG)) out.add(new Root(load(name), where + " → new " + simple(name)));
                }
                case TypeInsnNode t when t.getOpcode() == Opcodes.CHECKCAST && f != null ->
                        collect(f.getStack(f.getStackSize() - 1), mn, frames, where, out, seen);
                case FieldInsnNode fi when fi.owner.startsWith("net/slavus/spaas/") -> {
                    try {
                        Field field = field(load(fi.owner.replace('/', '.')), fi.name);
                        if (field != null) out.add(new Root(field.getGenericType(), where + " → " + fi.name));
                    } catch (IllegalStateException e) {
                        // klasa se ne može učitati: preskoči
                    }
                }
                case VarInsnNode load when load.getOpcode() == Opcodes.ALOAD && f != null -> {
                    for (AbstractInsnNode store : f.getLocal(load.var).insns) {
                        if (store instanceof VarInsnNode s && s.getOpcode() == Opcodes.ASTORE) {
                            Frame<SourceValue> before = frames[mn.instructions.indexOf(store)];
                            if (before != null) {
                                collect(before.getStack(before.getStackSize() - 1), mn, frames, where, out, seen);
                            }
                        }
                    }
                }
                case org.objectweb.asm.tree.InsnNode dup when dup.getOpcode() == Opcodes.DUP && f != null ->
                        collect(f.getStack(f.getStackSize() - 1), mn, frames, where, out, seen);
                case VarInsnNode store when store.getOpcode() == Opcodes.ASTORE && f != null ->
                        collect(f.getStack(f.getStackSize() - 1), mn, frames, where, out, seen);
                default -> { /* konstanta, parametar, lambda...: nema tipa iz spaasa */ }
            }
        }
    }

    private static String simple(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static Field field(Class<?> c, String name) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (f.getName().equals(name)) return f;
            }
        }
        return null;
    }

    /** Metoda poziva po imenu i deskriptoru, u klasi, nadklasama i sučeljima. */
    private static Method resolve(MethodInsnNode call) {
        Class<?> owner;
        try {
            owner = load(call.owner.replace('/', '.'));
        } catch (IllegalStateException e) {
            return null;
        }
        List<Class<?>> todo = new ArrayList<>(List.of(owner));
        Set<Class<?>> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            Class<?> k = todo.removeFirst();
            if (k == null || !seen.add(k)) continue;
            for (Method m : k.getDeclaredMethods()) {
                if (m.getName().equals(call.name) && org.objectweb.asm.Type.getMethodDescriptor(m).equals(call.desc)) {
                    return m;
                }
            }
            todo.add(k.getSuperclass());
            todo.addAll(Arrays.asList(k.getInterfaces()));
        }
        return null;
    }
}
