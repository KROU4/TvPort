package tvport;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

final class NativeCompiler {
    private static final String ACTIVITY = "Landroid/app/Activity;";
    private static final int MAX_CLASSES = 100_000;
    private static final int MAX_ACTIVE_CLASSES = 512;
    private static final int MAX_METHODS = 2_048;
    private static final int MAX_REGISTERS = 512;
    private static final int MAX_WORDS = 250_000;
    private static final int MAX_INHERITANCE = 128;
    private static final int MAX_MEMBER_COUNT = 8192;
    private static final int MAX_TEXT = 2_000_000;
    // Reserve room for the runtime's built-in framework ancestry in its 512-node type test budget.
    private static final int MAX_TYPE_GRAPH_NODES = 448;
    private static final int MAX_TYPE_GRAPH_EDGES = 4096;
    private static final int MAX_EXPANDED_PAYLOAD_ITEMS = 250_000;
    private static final Set<String> CALLBACKS = Set.of(
            "onClick(Landroid/view/View;)V", "onLongClick(Landroid/view/View;)Z",
            "onTouch(Landroid/view/View;Landroid/view/MotionEvent;)Z",
            "onFling(Landroid/view/MotionEvent;Landroid/view/MotionEvent;FF)Z",
            "onDown(Landroid/view/MotionEvent;)Z", "onSingleTapUp(Landroid/view/MotionEvent;)Z",
            "onDoubleTap(Landroid/view/MotionEvent;)Z", "onLongPress(Landroid/view/MotionEvent;)V");
    private static final Set<String> EXTERNAL_FIELDS = Set.of(
            "Landroid/view/WindowManager$LayoutParams;->screenBrightness:F",
            "Landroid/view/WindowManager$LayoutParams;->type:I");
    private static final Set<String> EXTERNAL_TYPES = Set.of(
            "Ljava/lang/Object;", "Ljava/lang/String;", "Ljava/lang/StringBuilder;",
            "Ljava/lang/CharSequence;", "Ljava/lang/Appendable;", "Ljava/lang/Comparable;",
            "Ljava/lang/Cloneable;", "Ljava/io/Serializable;", "Ljava/lang/Runnable;",
            "Ljava/lang/Integer;", "Ljava/lang/Math;",
            "Landroid/app/Activity;", "Landroid/content/Context;",
            "Landroid/content/res/Resources;", "Landroid/content/Intent;",
            "Landroid/content/SharedPreferences;", "Landroid/content/SharedPreferences$Editor;",
            "Landroid/preference/PreferenceManager;", "Landroid/util/Log;",
            "Landroid/os/Bundle;", "Landroid/os/PowerManager;", "Landroid/os/PowerManager$WakeLock;",
            "Landroid/view/View;", "Landroid/view/ViewGroup;", "Landroid/view/Window;",
            "Landroid/view/WindowManager$LayoutParams;", "Landroid/view/MotionEvent;",
            "Landroid/view/View$OnClickListener;", "Landroid/view/View$OnLongClickListener;",
            "Landroid/view/View$OnTouchListener;", "Landroid/view/GestureDetector;",
            "Landroid/view/GestureDetector$SimpleOnGestureListener;",
            "Landroid/view/GestureDetector$OnGestureListener;",
            "Landroid/view/GestureDetector$OnDoubleTapListener;",
            "Landroid/widget/LinearLayout;", "Landroid/widget/FrameLayout;",
            "Landroid/widget/RelativeLayout;", "Landroid/widget/TextView;",
            "Landroid/widget/Button;", "Landroid/widget/EditText;", "Landroid/widget/VideoView;",
            "Landroid/widget/MediaController;", "Landroid/text/Editable;", "Landroid/net/Uri;",
            "Landroid/graphics/Color;");
    private static final Set<String> AMBIGUOUS_CAST_TYPES = Set.of(
            "Ljava/lang/String;", "Landroid/text/Editable;", "Ljava/io/Serializable;",
            "Ljava/lang/Comparable;", "Ljava/lang/Appendable;");
    private static final Map<String, String> EXTERNAL_PARENTS = Map.ofEntries(
            Map.entry("Landroid/widget/VideoView;", "Landroid/view/View;"),
            Map.entry("Landroid/widget/MediaController;", "Landroid/widget/FrameLayout;"),
            Map.entry("Landroid/widget/Button;", "Landroid/widget/TextView;"),
            Map.entry("Landroid/widget/EditText;", "Landroid/widget/TextView;"),
            Map.entry("Landroid/widget/TextView;", "Landroid/view/View;"),
            Map.entry("Landroid/widget/LinearLayout;", "Landroid/view/ViewGroup;"),
            Map.entry("Landroid/widget/FrameLayout;", "Landroid/view/ViewGroup;"),
            Map.entry("Landroid/widget/RelativeLayout;", "Landroid/view/ViewGroup;"),
            Map.entry("Landroid/view/ViewGroup;", "Landroid/view/View;"),
            Map.entry("Landroid/app/Activity;", "Landroid/content/Context;"),
            Map.entry("Ljava/lang/String;", "Ljava/lang/Object;"));
    private static final Map<String, List<String>> EXTERNAL_INTERFACES = Map.ofEntries(
            Map.entry("Landroid/view/GestureDetector$SimpleOnGestureListener;",
                    List.of("Landroid/view/GestureDetector$OnGestureListener;",
                            "Landroid/view/GestureDetector$OnDoubleTapListener;")),
            Map.entry("Ljava/lang/String;",
                    List.of("Ljava/lang/CharSequence;", "Ljava/io/Serializable;", "Ljava/lang/Comparable;")),
            Map.entry("Ljava/lang/Integer;", List.of("Ljava/io/Serializable;", "Ljava/lang/Comparable;")),
            Map.entry("Landroid/os/Bundle;", List.of("Ljava/lang/Cloneable;")),
            Map.entry("Landroid/content/Intent;", List.of("Ljava/lang/Cloneable;")),
            Map.entry("Landroid/net/Uri;", List.of("Ljava/lang/Comparable;")),
            Map.entry("Ljava/lang/StringBuilder;",
                    List.of("Ljava/lang/CharSequence;", "Ljava/lang/Appendable;", "Ljava/io/Serializable;")),
            Map.entry("Landroid/text/Editable;", List.of("Ljava/lang/CharSequence;", "Ljava/lang/Appendable;")));

    private record Bound(DexFile dex, DexFile.Method method) {}
    private record VirtualCall(String source, String owner, String signature) {}
    private record ReachableCall(String source, String target, int opcode) {}
    private record TypeRelation(String type, String ancestor) {}

    private final Map<String, DexFile> classes = new HashMap<>();
    private final Map<String, Map<String, Bound>> definitions = new HashMap<>();
    private final Map<String, Map<String, DexFile.DeclaredField>> fieldDefinitions = new HashMap<>();
    private final Map<String, List<String>> interfaceDefinitions = new HashMap<>();
    private final Map<TypeRelation, Boolean> subtypeCache = new HashMap<>();
    private final Map<String, Object> output = new LinkedHashMap<>();
    private final Map<String, Object> parents = new LinkedHashMap<>();
    private final Map<String, Object> interfaces = new LinkedHashMap<>();
    private final Map<String, Object> statics = new LinkedHashMap<>();
    private final Map<String, Bound> scheduled = new LinkedHashMap<>();
    private final ArrayDeque<Bound> pending = new ArrayDeque<>();
    private final Set<String> active = new HashSet<>();
    private final Set<String> typeGraphVisited = new HashSet<>();
    private final Set<String> typeGraphVisiting = new HashSet<>();
    private final Set<String> instantiated = new LinkedHashSet<>();
    private final Set<VirtualCall> virtualCalls = new LinkedHashSet<>();
    private final Set<VirtualCall> unresolvedCalls = new LinkedHashSet<>();
    private final Map<String, Set<String>> edges = new HashMap<>();
    private final Set<ReachableCall> reachableCalls = new LinkedHashSet<>();
    private final Set<String> contentMethods = new HashSet<>();
    private int words;
    private int textUnits;
    private int typeGraphEdges;
    private int expandedPayloadItems;
    private boolean usesLayout;
    private boolean usesMedia;

    static Map<String, Object> compile(List<DexFile> dex, String entry) throws IOException {
        return compile(dex, entry, Set.of());
    }

    static Map<String, Object> compile(List<DexFile> dex, String entry, Set<String> xmlHandlers) throws IOException {
        return new NativeCompiler(dex).compileEntry(entry, xmlHandlers);
    }

    private NativeCompiler(List<DexFile> files) {
        parents.putAll(new TreeMap<>(EXTERNAL_PARENTS));
        interfaces.putAll(new TreeMap<>(EXTERNAL_INTERFACES));
        for (DexFile file : files) {
            for (String descriptor : file.classes()) {
                require(classes.size() < MAX_CLASSES, "Too many classes");
                require(!EXTERNAL_TYPES.contains(descriptor), "App redefines a platform type: " + descriptor);
                require(classes.putIfAbsent(descriptor, file) == null, "Duplicate class: " + descriptor);
            }
        }
    }

    private Map<String, Object> compileEntry(String entry, Set<String> xmlHandlers) throws IOException {
        require(classes.containsKey(entry) && isSubtype(entry, ACTIVITY), "Entry must extend Android Activity");
        instantiate(entry);
        Bound constructor = exact(entry, "<init>()V");
        if (constructor != null) enqueue(constructor);
        Bound create = lookup(entry, "onCreate(Landroid/os/Bundle;)V");
        require(create != null, "Missing Activity.onCreate(Bundle)");
        enqueue(create);
        List<String> roots = new ArrayList<>();
        roots.add(key(create.method));
        if (constructor != null) roots.add(key(constructor.method));
        for (String lifecycle : List.of("onStart()V", "onResume()V", "onPause()V")) {
            Bound method = lookup(entry, lifecycle);
            if (method != null) {
                enqueue(method);
                if (!lifecycle.equals("onPause()V")) roots.add(key(method.method));
            }
        }
        require(xmlHandlers.size() <= MAX_METHODS, "Too many XML click handlers");
        for (String handler : xmlHandlers) {
            require(handler != null && !handler.isEmpty() && !handler.startsWith("<") && handler.indexOf('(') < 0,
                    "Invalid XML click handler name: " + handler);
            Bound target = lookup(entry, handler + "(Landroid/view/View;)V");
            require(target != null && (target.method.access() & (1 | 8)) == 1,
                    "XML click handler must be a public instance method taking View and returning void: " + handler);
            enqueue(target);
        }

        while (!pending.isEmpty()) {
            Bound bound = pending.remove();
            int wordCount = bound.dex.codeWordCount(bound.method);
            require(wordCount <= MAX_WORDS - words, "Too many reachable instruction words");
            DexFile.Method method = bound.dex.method(bound.method.index());
            String fullKey = key(method);
            require(method.code() != null, "Missing executable method: " + fullKey);
            require((method.access() & (0x100 | 0x400 | 0x20 | 0x20000)) == 0,
                    "Native, abstract or synchronized method: " + fullKey);
            require(method.registers() <= MAX_REGISTERS && method.ins() <= method.registers(),
                    "Too many registers in " + fullKey);
            require(method.ins() == argumentCount(method.proto()) + ((method.access() & 8) == 0 ? 1 : 0),
                    "Invalid incoming register count in " + fullKey);
            words += method.code().length;
            require(words <= MAX_WORDS, "Too many reachable instruction words");
            DexInstructions.Result decoded = DexInstructions.decode(this, bound.dex, method);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("regs", method.registers());
            body.put("ins", method.ins());
            body.put("code", decoded.code());
            if (!decoded.handlers().isEmpty()) body.put("handlers", decoded.handlers());
            output.put(fullKey, body);
        }

        for (VirtualCall call : unresolvedCalls) {
            if (classes.containsKey(call.owner)) {
                Bound declaration = lookup(call.owner, call.signature);
                if (declaration == null || (declaration.method.access() & 0x400) != 0) {
                    boolean implementation = false;
                    for (String type : instantiated) {
                        if (isSubtype(type, call.owner)) {
                            Bound target = lookup(type, call.signature);
                            implementation |= target != null && (target.method.access() & 0x400) == 0;
                        }
                    }
                    require(implementation, "No reachable implementation for " + call.owner + "->" + call.signature);
                }
            }
        }

        buildReachableEdges();
        require(reachesContent(roots), "No supported setContentView call reachable during Activity startup");
        Map<String, Object> program = new LinkedHashMap<>();
        program.put("entry", entry);
        program.put("methods", output);
        program.put("parents", parents);
        program.put("interfaces", interfaces);
        program.put("statics", statics);
        program.put("usesLayout", usesLayout);
        program.put("usesMedia", usesMedia);
        return program;
    }

    private boolean reachesContent(List<String> roots) {
        Set<String> seen = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            String method = queue.remove();
            if (!seen.add(method)) continue;
            if (contentMethods.contains(method)) return true;
            queue.addAll(edges.getOrDefault(method, Set.of()));
        }
        return false;
    }

    void reachableInvocation(DexFile.Method source, String target, int opcode) {
        reachableCalls.add(new ReachableCall(key(source), target, opcode));
    }

    private void buildReachableEdges() throws IOException {
        for (ReachableCall call : reachableCalls) {
            if (output.containsKey(call.target)) {
                edges.computeIfAbsent(call.source, ignored -> new HashSet<>()).add(call.target);
            }
            int separator = call.target.indexOf("->");
            String owner = call.target.substring(0, separator);
            String signature = call.target.substring(separator + 2);
            if (call.opcode == 110 || call.opcode == 114) {
                for (String actual : instantiated) {
                    if (!isSubtype(actual, owner)) continue;
                    Bound target = lookup(actual, signature);
                    if (target != null && output.containsKey(key(target.method))) {
                        edges.computeIfAbsent(call.source, ignored -> new HashSet<>()).add(key(target.method));
                    }
                }
            }
            if (owner.equals(ACTIVITY) && signature.startsWith("setContentView(")) {
                contentMethods.add(call.source);
                usesLayout |= signature.equals("setContentView(I)V");
            }
            if (owner.equals("Landroid/widget/VideoView;")
                    && (signature.startsWith("setVideoPath(") || signature.startsWith("setVideoURI("))) {
                usesMedia = true;
            }
        }
    }

    private Map<String, Bound> definitions(String owner) throws IOException {
        Map<String, Bound> cached = definitions.get(owner);
        if (cached != null) return cached;
        DexFile dex = classes.get(owner);
        if (dex == null) return Map.of();
        dex.checkMemberLimit(owner, MAX_MEMBER_COUNT);
        Map<String, Bound> methods = new HashMap<>();
        for (DexFile.Method method : dex.declarations(owner)) {
            if (method.name().equals("<clinit>")) {
                require(method.proto().equals("()V") && (method.access() & 8) != 0,
                        "Invalid class initializer declaration: " + owner);
            }
            countText(key(method));
            require(methods.putIfAbsent(signature(method), new Bound(dex, method)) == null,
                    "Duplicate method declaration: " + key(method));
        }
        definitions.put(owner, methods);
        return methods;
    }

    private Bound exact(String owner, String signature) throws IOException {
        return definitions(owner).get(signature);
    }

    private Bound lookup(String owner, String signature) throws IOException {
        for (String parent : hierarchy(owner)) {
            if (!classes.containsKey(parent)) break;
            Bound method = exact(parent, signature);
            if (method != null) return method;
            if (signature.startsWith("<")) break;
        }
        return null;
    }

    private List<String> hierarchy(String owner) {
        List<String> result = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        String current = owner;
        while (current != null) {
            require(visited.add(current) && result.size() < MAX_INHERITANCE, "Invalid class hierarchy: " + owner);
            result.add(current);
            DexFile dex = classes.get(current);
            current = dex == null ? EXTERNAL_PARENTS.get(current) : dex.superclass(current);
        }
        return result;
    }

    private boolean isSubtype(String type, String ancestor) throws IOException {
        if (ancestor.equals("Ljava/lang/Object;")) return true;
        TypeRelation relation = new TypeRelation(type, ancestor);
        Boolean cached = subtypeCache.get(relation);
        if (cached != null) return cached;
        Set<String> seen = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add(type);
        while (!queue.isEmpty()) {
            String next = queue.remove();
            if (next.equals(ancestor)) {
                if (subtypeCache.size() < 65_536) subtypeCache.put(relation, true);
                return true;
            }
            if (!seen.add(next)) continue;
            require(seen.size() <= 512, "Too many inherited types: " + type);
            DexFile dex = classes.get(next);
            String parent = dex == null ? EXTERNAL_PARENTS.get(next) : dex.superclass(next);
            if (parent != null) queue.add(parent);
            List<String> interfaces = interfaceDefinitions.get(next);
            if (interfaces == null) {
                interfaces = dex == null ? EXTERNAL_INTERFACES.getOrDefault(next, List.of()) : dex.interfaces(next);
                require(interfaces.size() <= 512, "Too many implemented interfaces: " + next);
                interfaceDefinitions.put(next, interfaces);
            }
            require(queue.size() + interfaces.size() <= 4096, "Too many inherited type relationships");
            queue.addAll(interfaces);
        }
        if (subtypeCache.size() < 65_536) subtypeCache.put(relation, false);
        return false;
    }

    private void activate(String type) throws IOException {
        registerTypeGraph(type, 0);
        List<String> chain = hierarchy(type);
        for (int i = chain.size() - 1; i >= 0; i--) {
            String owner = chain.get(i);
            DexFile dex = classes.get(owner);
            if (dex == null || !active.add(owner)) continue;
            require(active.size() <= MAX_ACTIVE_CLASSES, "Too many reachable app classes");
            String parent = dex.superclass(owner);
            if (parent != null) parents.put(owner, parent);
            if (!dex.isInterface(owner)) checkDefaultInterfaceInitializers(owner);
            Bound initializer = exact(owner, "<clinit>()V");
            if (initializer != null) {
                enqueue(initializer);
            }
        }
    }

    private void checkDefaultInterfaceInitializers(String owner) throws IOException {
        ArrayDeque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.addAll(classes.get(owner).interfaces(owner));
        while (!queue.isEmpty()) {
            String next = queue.remove();
            if (!seen.add(next)) continue;
            require(seen.size() <= 512, "Too many inherited interfaces: " + owner);
            DexFile dex = classes.get(next);
            if (dex == null) continue;
            require(dex.isInterface(next), "Invalid interface declaration: " + next);
            if (exact(next, "<clinit>()V") != null) {
                for (Bound member : definitions(next).values()) {
                    if (!member.method.name().startsWith("<")
                            && (member.method.access() & (2 | 8 | 0x400)) == 0) {
                        throw unsupported("Unsupported default-interface initializer: " + next);
                    }
                }
            }
            List<String> interfaces = dex.interfaces(next);
            require(queue.size() + interfaces.size() <= 4096, "Too many inherited interface relationships");
            queue.addAll(interfaces);
        }
    }

    void instantiate(String type) throws IOException {
        require(type.startsWith("L") && type.endsWith(";"), "Invalid object type: " + type);
        registerTypeGraph(type, 0);
        if (!classes.containsKey(type)) {
            require(AndroidApi.supportsConstruction(type), "Unsupported constructed type: " + type);
            return;
        }
        activate(type);
        if (!instantiated.add(type)) return;
        for (String callback : CALLBACKS) {
            Bound method = lookup(type, callback);
            if (method != null) enqueue(method);
        }
        for (VirtualCall call : virtualCalls) dispatch(call, type);
    }

    private void enqueue(Bound method) throws IOException {
        String fullKey = key(method.method);
        if (scheduled.containsKey(fullKey)) return;
        activate(method.method.owner());
        if (scheduled.containsKey(fullKey)) return;
        require(scheduled.size() < MAX_METHODS, "Too many reachable methods");
        scheduled.put(fullKey, method);
        pending.add(method);
    }

    private void dispatch(VirtualCall call, String actual) throws IOException {
        if (!isSubtype(actual, call.owner)) return;
        Bound target = lookup(actual, call.signature);
        if (target != null && (target.method.access() & 0x400) == 0) enqueue(target);
    }

    String invoke(DexFile.Method source, int opcode, DexFile.Method reference, List<Integer> registers)
            throws IOException {
        String name = signature(reference);
        String owner = reference.owner();
        String fullKey = key(reference);
        String sourceKey = key(source);
        boolean isStatic = opcode == 113;
        require(registers.size() == argumentCount(reference.proto()) + (isStatic ? 0 : 1),
                "Invalid invoke register count: " + fullKey);
        require(!reference.name().equals("<clinit>"), "Explicit class initializer call: " + fullKey);
        require(!reference.name().equals("<init>") || opcode == 112, "Invalid constructor invocation");

        Bound target = opcode == 112 ? exact(owner, name) : lookup(owner, name);
        boolean virtual = opcode == 110 || opcode == 114;
        if (virtual) {
            VirtualCall call = new VirtualCall(sourceKey, owner, name);
            virtualCalls.add(call);
            require(virtualCalls.size() <= 4096, "Too many virtual dispatch sites");
            for (String actual : instantiated) dispatch(call, actual);
        }

        if (target != null) {
            require(((target.method.access() & 8) != 0) == isStatic, "Method access mismatch: " + fullKey);
            if ((target.method.access() & 0x400) != 0) {
                require(virtual, "Abstract direct method: " + fullKey);
                unresolvedCalls.add(new VirtualCall(sourceKey, owner, name));
                return fullKey;
            }
            enqueue(target);
            return key(target.method);
        }

        List<String> candidates = opcode == 112 ? List.of(owner) : hierarchy(owner);
        for (String candidate : candidates) {
            if (classes.containsKey(candidate)) continue;
            String candidateKey = candidate + "->" + name;
            if (AndroidApi.supports(candidateKey)) {
                require(AndroidApi.isStatic(candidateKey) == isStatic, "Framework method access mismatch: " + fullKey);
                return candidateKey;
            }
        }
        if (virtual && classes.containsKey(owner)) {
            // An interface declaration can have implementations in other reachable classes.
            for (String actual : instantiated) {
                if (isSubtype(actual, owner) && lookup(actual, name) != null) return fullKey;
            }
        }
        throw unsupported("Unsupported method: " + fullKey);
    }

    String field(DexFile.Field reference, boolean isStatic) throws IOException {
        String name = reference.name() + ":" + reference.type();
        String fullKey = reference.owner() + "->" + name;
        checkType(reference.type(), false);
        for (String owner : hierarchy(reference.owner())) {
            DexFile dex = classes.get(owner);
            if (dex == null) break;
            Map<String, DexFile.DeclaredField> declared = fieldDefinitions.get(owner);
            if (declared == null) {
                dex.checkMemberLimit(owner, MAX_MEMBER_COUNT);
                declared = new HashMap<>();
                for (DexFile.DeclaredField field : dex.declaredFields(owner)) {
                    String part = field.field().name() + ":" + field.field().type();
                    countText(part);
                    require(declared.putIfAbsent(part, field) == null, "Duplicate field: " + owner + "->" + part);
                }
                fieldDefinitions.put(owner, declared);
            }
            DexFile.DeclaredField value = declared.get(name);
            if (value == null) continue;
            require(((value.access() & 8) != 0) == isStatic, "Field access mismatch: " + fullKey);
            activate(owner);
            String key = owner + "->" + name;
            if (isStatic && value.value() != null) {
                boolean referenceType = reference.type().startsWith("L") || reference.type().startsWith("[");
                require(referenceType == (value.value() instanceof String), "Invalid static initial value: " + key);
                if (!statics.containsKey(key) && value.value() instanceof String text) countText(text);
                statics.putIfAbsent(key, value.value());
            }
            return key;
        }
        require(!isStatic && EXTERNAL_FIELDS.contains(fullKey), "Unsupported field: " + fullKey);
        return fullKey;
    }

    String constantString(DexFile dex, int index) throws IOException {
        String text = dex.string(index, MAX_TEXT - textUnits);
        countText(text);
        return text;
    }

    void verifyReferenceType(String descriptor, boolean cast) throws IOException {
        checkType(descriptor, false);
        int component = 0;
        while (descriptor.charAt(component) == '[') component++;
        if (descriptor.charAt(component) != 'L') return;
        String type = descriptor.substring(component);
        // The modeled runtime currently represents String and Editable using the same JS value.
        // Their distinct assignability relationships cannot be decided with that representation.
        if (cast && component == 0) require(!AMBIGUOUS_CAST_TYPES.contains(type), "Unsupported type test: " + descriptor);
        registerTypeGraph(type, 0);
    }

    private void registerTypeGraph(String type, int depth) throws IOException {
        require(depth < MAX_INHERITANCE, "Type graph depth exceeded: " + type);
        if (typeGraphVisited.contains(type)) return;
        require(typeGraphVisiting.add(type), "Cyclic type graph: " + type);
        require(typeGraphVisited.size() + typeGraphVisiting.size() <= MAX_TYPE_GRAPH_NODES,
                "Too many referenced types");
        DexFile dex = classes.get(type);
        if (dex == null) {
            require(EXTERNAL_TYPES.contains(type), "Unknown external type: " + type);
        } else {
            String superclass = dex.superclass(type);
            require(superclass != null, "Missing superclass: " + type);
            DexFile superclassDex = classes.get(superclass);
            require(superclassDex == null || !superclassDex.isInterface(superclass),
                    "Invalid superclass reference: " + superclass);
            if (dex.isInterface(type)) {
                require(superclass.equals("Ljava/lang/Object;"), "Invalid interface superclass: " + type);
            }
            List<String> direct = dex.interfaces(type);
            require(direct.size() <= 512 && new HashSet<>(direct).size() == direct.size(),
                    "Invalid direct interfaces: " + type);
            typeGraphEdges += direct.size() + 1;
            require(typeGraphEdges <= MAX_TYPE_GRAPH_EDGES, "Too many type graph edges");
            parents.put(type, superclass);
            registerTypeGraph(superclass, depth + 1);
            if (!direct.isEmpty()) interfaces.put(type, direct);
            for (String parent : direct) {
                DexFile parentDex = classes.get(parent);
                require(parentDex == null || parentDex.isInterface(parent), "Invalid interface reference: " + parent);
                registerTypeGraph(parent, depth + 1);
            }
        }
        typeGraphVisiting.remove(type);
        typeGraphVisited.add(type);
    }

    void reservePayloadItems(int count) {
        require(count >= 0 && count <= MAX_EXPANDED_PAYLOAD_ITEMS - expandedPayloadItems,
                "Too many expanded switch or array payload elements");
        expandedPayloadItems += count;
    }

    private void countText(String text) {
        require(text.length() <= MAX_TEXT - textUnits, "Too much reachable descriptor or string data");
        textUnits += text.length();
    }

    static String key(DexFile.Method method) {
        return method.owner() + "->" + signature(method);
    }

    private static String signature(DexFile.Method method) {
        return method.name() + method.proto();
    }

    static void checkType(String descriptor, boolean permitVoid) {
        require(typeEnd(descriptor, 0, permitVoid) == descriptor.length(), "Invalid type: " + descriptor);
    }

    private static int typeEnd(String text, int start, boolean permitVoid) {
        int position = start;
        while (position < text.length() && text.charAt(position) == '[') {
            position++;
            permitVoid = false;
            require(position - start <= 64, "Array dimensions exceed supported limit");
        }
        require(position < text.length(), "Invalid type descriptor");
        char kind = text.charAt(position);
        if (kind == 'L') {
            int end = text.indexOf(';', position + 1);
            require(end > position + 1, "Invalid object descriptor");
            return end + 1;
        }
        require("ZBSCIF".indexOf(kind) >= 0 || (permitVoid && kind == 'V'),
                "Unsupported type in descriptor: " + text);
        return position + 1;
    }

    static int argumentCount(String prototype) {
        require(prototype.startsWith("("), "Invalid method prototype");
        int count = 0;
        int position = 1;
        while (position < prototype.length() && prototype.charAt(position) != ')') {
            position = typeEnd(prototype, position, false);
            count++;
        }
        require(position < prototype.length() && typeEnd(prototype, position + 1, true) == prototype.length(),
                "Invalid method prototype: " + prototype);
        return count;
    }

    static void require(boolean condition, String detail) {
        if (!condition) throw unsupported(detail);
    }

    static UnsupportedOperationException unsupported(String detail) {
        return new UnsupportedOperationException(detail);
    }
}
