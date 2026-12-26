package dev.horizonjvm.mixin;

import dev.horizonjvm.core.MiniJson;
import dev.horizonjvm.core.NativeBridge;
import dev.horizonjvm.hollow.AccessWidenerTable;
import dev.horizonjvm.hollow.BytecodeTransformer;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Annotation;
import java.lang.classfile.AnnotationElement;
import java.lang.classfile.AnnotationValue;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Inspects Fabric/Sponge Mixin configurations (`*.mixins.json`) and `@Mixin` bytecode
 * using JDK 25 `java.lang.classfile`, automatically routing vanilla injection targets to
 * corresponding Horizon Engine hooks and reporting unmapped deep bytecode injections clearly.
 */
public final class MixinEngine {
    public record RoutedInjection(
        String modId,
        String mixinClass,
        String targetClass,
        String targetMethod,
        String atValue,
        boolean cancellable,
        String handlerMethod,
        String handlerDescriptor,
        String horizonHook
    ) {}

    public record DiagnosticReport(
        List<RoutedInjection> routed,
        List<String> unmapped
    ) {}

    // Maps (targetClassInternal#methodNamePrefix -> Horizon hook name)
    private static final Map<String, String> VANILLA_TO_HORIZON_HOOK = new LinkedHashMap<>();

    static {
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/world/entity/LivingEntity#die", "living_death");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/world/entity/LivingEntity#hurtServer", "living_incoming_damage");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/world/entity/LivingEntity#hurt", "living_incoming_damage");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/world/entity/Entity#tick", "entity_tick");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/world/entity/LivingEntity#tick", "entity_tick");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/world/entity/player/Player#tick", "entity_tick");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/server/level/ServerPlayer#tick", "entity_tick");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/server/MinecraftServer#tickServer", "server_tick");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/server/level/ServerPlayerGameMode#destroyBlock", "break_block");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/server/level/ServerPlayerGameMode#useItemOn", "use_item_on_block");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/server/level/ServerPlayerGameMode#useItem", "right_click_item");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/server/players/PlayerList#broadcastChatMessage", "server_chat");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/server/players/PlayerList#placeNewPlayer", "player_logged_in");
        VANILLA_TO_HORIZON_HOOK.put("net/minecraft/server/players/PlayerList#remove", "player_logged_out");
    }

    private record AccessorWeave(
        boolean isInvoker,
        boolean isStatic,
        boolean isSetter,
        String targetClass,
        String stubMethodName,
        String stubMethodDesc,
        String targetMemberName,
        String targetMemberDesc
    ) {}

    private record InterfaceImplWeave(
        String mixinInternal,
        String targetClass,
        List<String> interfaces,
        List<FieldSpec> fields,
        List<MethodSpec> methods,
        Map<String, String> defaultCtorInitByField
    ) {}

    private record FieldSpec(String name, String desc, int flags) {}
    private record MethodSpec(String name, String desc, int flags, byte[] mixinClassBytes) {}

    public record TickInjectSpec(String modId, String targetClass, String wovenMethodName) {}

    private record TickInjectWeave(
        String modId,
        String mixinInternal,
        String targetClass,
        String originalMethodName,
        String wovenMethodName,
        String desc,
        byte[] mixinClassBytes,
        Map<String, String> defaultInit
    ) {}

    private final AccessWidenerTable awTable;
    private final List<RoutedInjection> routed = new ArrayList<>();
    private final List<String> unmapped = new ArrayList<>();
    private final Map<String, List<AccessorWeave>> staticWeavesByMixin = new HashMap<>();
    private final Map<String, List<AccessorWeave>> instanceWeavesByTarget = new HashMap<>();
    private final Map<String, List<InterfaceImplWeave>> interfaceWeavesByTarget = new HashMap<>();
    private final Map<String, List<TickInjectWeave>> tickWeavesByTarget = new HashMap<>();
    private final List<TickInjectSpec> entityTickSpecs = new ArrayList<>();
    private final Set<String> scannedConfigs = new HashSet<>();

    public List<TickInjectSpec> getEntityTickWeaves() {
        return List.copyOf(entityTickSpecs);
    }

    public MixinEngine() {
        this(null, null);
    }

    public MixinEngine(AccessWidenerTable awTable, BytecodeTransformer transformer) {
        this.awTable = awTable;
        if (transformer != null) {
            transformer.addWeaver(this::weaveAccessorsAndInvokers);
        }
    }

    public void scanJarMixinConfig(String modId, JarFile jar, String configPath) {
        if (!scannedConfigs.add(modId + ":" + configPath)) {
            return;
        }
        JarEntry cfgEntry = jar.getJarEntry(configPath);
        if (cfgEntry == null) {
            NativeBridge.logWarn("Mixin config not found in " + modId + ": " + configPath);
            return;
        }
        try (InputStream in = jar.getInputStream(cfgEntry)) {
            String json = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            Map<String, Object> root = MiniJson.parseObject(json);
            String pkg = MiniJson.str(root, "package", "");
            List<String> mixinNames = new ArrayList<>();
            collectStrings(MiniJson.arr(root, "mixins"), mixinNames);
            collectStrings(MiniJson.arr(root, "server"), mixinNames);
            collectStrings(MiniJson.arr(root, "client"), mixinNames);

            for (String rel : mixinNames) {
                String fullBinary = pkg.isEmpty() ? rel : pkg + "." + rel;
                String classPath = fullBinary.replace('.', '/') + ".class";
                JarEntry clsEntry = jar.getJarEntry(classPath);
                if (clsEntry == null) {
                    unmapped.add(modId + ": missing mixin class " + fullBinary);
                    continue;
                }
                try (InputStream cin = jar.getInputStream(clsEntry)) {
                    analyzeMixinBytecode(modId, fullBinary, cin.readAllBytes());
                }
            }
        } catch (IOException e) {
            NativeBridge.logWarn("Failed reading mixin config " + configPath + " in " + modId + ": " + e);
        }
    }

    private void analyzeMixinBytecode(String modId, String mixinClass, byte[] bytes) {
        ClassModel cm = ClassFile.of().parse(bytes);
        List<String> targets = extractMixinTargets(cm);
        if (targets.isEmpty()) {
            unmapped.add(modId + ": " + mixinClass + " has no @Mixin targets");
            return;
        }

        String mixinInternal = mixinClass.replace('.', '/');
        boolean isInterface = cm.flags().has(AccessFlag.INTERFACE);

        // Universal Mixin interface implementation weaving (`@Mixin(Target.class) class FooMixin implements SomeDataHolder`):
        // Injects implemented interfaces, backing non-@Shadow fields, and public interface-implementing methods onto Target!
        if (!isInterface && !cm.interfaces().isEmpty()) {
            registerInterfaceImplWeave(modId, mixinInternal, targets, cm, bytes);
        }

        for (MethodModel mm : cm.methods()) {
            for (Annotation ann : methodAnnotations(mm)) {
                String annDesc = ann.className().stringValue();
                if ("Lorg/spongepowered/asm/mixin/gen/Invoker;".equals(annDesc)) {
                    registerInvoker(modId, mixinInternal, isInterface, targets, mm, ann);
                    continue;
                }
                if ("Lorg/spongepowered/asm/mixin/gen/Accessor;".equals(annDesc)) {
                    registerAccessor(modId, mixinInternal, isInterface, targets, mm, ann);
                    continue;
                }
                if ("Lorg/spongepowered/asm/mixin/injection/Inject;".equals(annDesc)) {
                    List<String> methods = extractStringArray(ann, "method");
                    String atVal = extractAtValue(ann);
                    boolean cancellable = extractBool(ann, "cancellable", false);
                    for (String target : targets) {
                        for (String mSpec : methods) {
                            String methodName = stripDescriptor(mSpec);
                            String key = target + "#" + methodName;
                            String hook = VANILLA_TO_HORIZON_HOOK.get(key);
                            if (hook != null) {
                                RoutedInjection ri = new RoutedInjection(
                                    modId,
                                    mixinClass,
                                    target,
                                    methodName,
                                    atVal,
                                    cancellable,
                                    mm.methodName().stringValue(),
                                    mm.methodType().stringValue(),
                                    hook
                                );
                                routed.add(ri);
                                NativeBridge.logInfo(
                                    "[MixinRouter] " + modId + ": " + mixinClass + "." + ri.handlerMethod()
                                        + " -> " + target + "#" + methodName + " (" + atVal + ") => Horizon hook `" + hook + "`"
                                );
                                if ("entity_tick".equals(hook)
                                    && !mm.flags().has(AccessFlag.STATIC)
                                    && "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V".equals(mm.methodType().stringValue())) {
                                    String safeMod = modId.replaceAll("[^a-zA-Z0-9_]", "_");
                                    String wovenName = "horizon$tick$" + safeMod + "$" + mm.methodName().stringValue();
                                    Map<String, String> defaultInit = extractDefaultCtorFieldInits(cm, mixinInternal);
                                    tickWeavesByTarget
                                        .computeIfAbsent(target, k -> new ArrayList<>())
                                        .add(new TickInjectWeave(
                                            modId, mixinInternal, target,
                                            mm.methodName().stringValue(), wovenName,
                                            mm.methodType().stringValue(), bytes, defaultInit
                                        ));
                                    entityTickSpecs.add(new TickInjectSpec(modId, target, wovenName));
                                    NativeBridge.logInfo(
                                        "[MixinWeaver] " + modId + ": @Inject(tick) " + mixinInternal + "." + mm.methodName().stringValue()
                                            + " -> " + target + "." + wovenName
                                    );
                                }
                            } else {
                                String note = modId + ": " + mixinClass + "." + mm.methodName().stringValue()
                                    + " -> " + target + "#" + mSpec + " (" + atVal + ") [unmapped]";
                                unmapped.add(note);
                                NativeBridge.logWarn("[MixinRouter] " + note);
                            }
                        }
                    }
                }
            }
        }
    }

    public List<RoutedInjection> routedForHook(String horizonHook) {
        List<RoutedInjection> result = new ArrayList<>();
        for (RoutedInjection r : routed) {
            if (horizonHook.equals(r.horizonHook())) result.add(r);
        }
        return result;
    }

    public DiagnosticReport report() {
        return new DiagnosticReport(List.copyOf(routed), List.copyOf(unmapped));
    }

    private static List<String> extractMixinTargets(ClassModel cm) {
        List<String> targets = new ArrayList<>();
        for (Annotation ann : classAnnotations(cm)) {
            if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(ann.className().stringValue())) {
                for (AnnotationElement el : ann.elements()) {
                    String elName = el.name().stringValue();
                    if ("value".equals(elName)) {
                        extractClassValues(el.value(), targets);
                    } else if ("targets".equals(elName)) {
                        extractStringValues(el.value(), targets);
                    }
                }
            }
        }
        return targets;
    }

    private static List<Annotation> classAnnotations(ClassModel cm) {
        List<Annotation> list = new ArrayList<>();
        for (var attr : cm.attributes()) {
            if (attr instanceof RuntimeVisibleAnnotationsAttribute rva) list.addAll(rva.annotations());
            if (attr instanceof RuntimeInvisibleAnnotationsAttribute ria) list.addAll(ria.annotations());
        }
        return list;
    }

    private static List<Annotation> methodAnnotations(MethodModel mm) {
        List<Annotation> list = new ArrayList<>();
        for (var attr : mm.attributes()) {
            if (attr instanceof RuntimeVisibleAnnotationsAttribute rva) list.addAll(rva.annotations());
            if (attr instanceof RuntimeInvisibleAnnotationsAttribute ria) list.addAll(ria.annotations());
        }
        return list;
    }

    private static void extractClassValues(AnnotationValue val, List<String> out) {
        if (val instanceof AnnotationValue.OfClass oc) {
            out.add(descriptorToInternal(oc.className().stringValue()));
        } else if (val instanceof AnnotationValue.OfArray arr) {
            for (AnnotationValue v : arr.values()) extractClassValues(v, out);
        }
    }

    private static void extractStringValues(AnnotationValue val, List<String> out) {
        if (val instanceof AnnotationValue.OfString os) {
            out.add(os.stringValue().replace('.', '/'));
        } else if (val instanceof AnnotationValue.OfArray arr) {
            for (AnnotationValue v : arr.values()) extractStringValues(v, out);
        }
    }

    private static List<String> extractStringArray(Annotation ann, String key) {
        List<String> out = new ArrayList<>();
        for (AnnotationElement el : ann.elements()) {
            if (key.equals(el.name().stringValue())) {
                extractStringValues(el.value(), out);
            }
        }
        return out;
    }

    private static String extractAtValue(Annotation ann) {
        for (AnnotationElement el : ann.elements()) {
            if ("at".equals(el.name().stringValue())) {
                AnnotationValue v = el.value();
                if (v instanceof AnnotationValue.OfArray arr && !arr.values().isEmpty()) {
                    v = arr.values().getFirst();
                }
                if (v instanceof AnnotationValue.OfAnnotation oa) {
                    for (AnnotationElement inner : oa.annotation().elements()) {
                        if ("value".equals(inner.name().stringValue()) && inner.value() instanceof AnnotationValue.OfString os) {
                            return os.stringValue();
                        }
                    }
                }
            }
        }
        return "HEAD";
    }

    private static boolean extractBool(Annotation ann, String key, boolean def) {
        for (AnnotationElement el : ann.elements()) {
            if (key.equals(el.name().stringValue()) && el.value() instanceof AnnotationValue.OfBoolean ob) {
                return ob.booleanValue();
            }
        }
        return def;
    }

    private static String descriptorToInternal(String desc) {
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1);
        }
        return desc.replace('.', '/');
    }

    private static String stripDescriptor(String methodSpec) {
        int lp = methodSpec.indexOf('(');
        String name = lp >= 0 ? methodSpec.substring(0, lp) : methodSpec;
        int dot = Math.max(name.lastIndexOf('.'), name.lastIndexOf(';'));
        return dot >= 0 ? name.substring(dot + 1) : name;
    }

    private static void collectStrings(List<Object> arr, List<String> out) {
        if (arr == null) return;
        for (Object o : arr) {
            if (o instanceof String s) out.add(s);
        }
    }

    // ---- Universal @Invoker / @Accessor JDK 25 ClassFile Weaver ----

    private void registerInvoker(String modId, String mixinInternal, boolean isInterface, List<String> targets, MethodModel mm, Annotation ann) {
        String stubName = mm.methodName().stringValue();
        String stubDesc = mm.methodType().stringValue();
        boolean isStatic = mm.flags().has(AccessFlag.STATIC);
        String explicit = extractStringValue(ann, "value");
        String targetMethod = (explicit != null && !explicit.isEmpty())
            ? stripDescriptor(explicit)
            : inferInvokerName(stubName);
        boolean isCtor = "<init>".equals(targetMethod) || stubName.startsWith("create") && explicit != null && explicit.equals("<init>");
        String targetDesc = isCtor ? toVoidDescriptor(stubDesc) : stubDesc;

        for (String target : targets) {
            if (awTable != null) {
                awTable.widenMethod(target, targetMethod, targetDesc);
                if (!isStatic && isInterface) {
                    awTable.injectInterface(target, mixinInternal);
                }
            }
            AccessorWeave weave = new AccessorWeave(true, isStatic, false, target, stubName, stubDesc, targetMethod, targetDesc);
            if (isStatic) {
                staticWeavesByMixin.computeIfAbsent(mixinInternal, k -> new ArrayList<>()).add(weave);
            } else if (isInterface) {
                instanceWeavesByTarget.computeIfAbsent(target, k -> new ArrayList<>()).add(weave);
            }
            NativeBridge.logInfo(
                "[MixinWeaver] " + modId + ": @Invoker " + mixinInternal + "." + stubName
                    + " -> " + target + "#" + targetMethod + targetDesc
            );
        }
    }

    private void registerAccessor(String modId, String mixinInternal, boolean isInterface, List<String> targets, MethodModel mm, Annotation ann) {
        String stubName = mm.methodName().stringValue();
        String stubDesc = mm.methodType().stringValue();
        boolean isStatic = mm.flags().has(AccessFlag.STATIC);
        MethodTypeDesc mtd = MethodTypeDesc.ofDescriptor(stubDesc);
        boolean isSetter = mtd.parameterCount() == 1 && mtd.returnType().descriptorString().equals("V");
        String fieldDesc = isSetter ? mtd.parameterType(0).descriptorString() : mtd.returnType().descriptorString();
        String explicit = extractStringValue(ann, "value");
        String targetField = (explicit != null && !explicit.isEmpty())
            ? explicit
            : inferAccessorName(stubName);

        for (String target : targets) {
            if (awTable != null) {
                awTable.widenField(target, targetField, fieldDesc, isSetter);
                if (!isStatic && isInterface) {
                    awTable.injectInterface(target, mixinInternal);
                }
            }
            AccessorWeave weave = new AccessorWeave(false, isStatic, isSetter, target, stubName, stubDesc, targetField, fieldDesc);
            if (isStatic) {
                staticWeavesByMixin.computeIfAbsent(mixinInternal, k -> new ArrayList<>()).add(weave);
            } else if (isInterface) {
                instanceWeavesByTarget.computeIfAbsent(target, k -> new ArrayList<>()).add(weave);
            }
            NativeBridge.logInfo(
                "[MixinWeaver] " + modId + ": @Accessor " + mixinInternal + "." + stubName
                    + " -> " + target + "." + targetField + ":" + fieldDesc
            );
        }
    }

    private void registerInterfaceImplWeave(
        String modId, String mixinInternal, List<String> targets, ClassModel cm, byte[] mixinBytes
    ) {
        List<String> ifaces = new ArrayList<>();
        for (var iface : cm.interfaces()) {
            String ifaceInternal = iface.asInternalName();
            if (!ifaceInternal.startsWith("org/spongepowered/asm/")) {
                ifaces.add(ifaceInternal);
            }
        }
        if (ifaces.isEmpty()) return;

        List<FieldSpec> fields = new ArrayList<>();
        for (FieldModel fm : cm.fields()) {
            if (fm.flags().has(AccessFlag.STATIC)) continue;
            if (hasMixinShadowOrExcludedAnnotation(fieldAnnotations(fm))) continue;
            fields.add(new FieldSpec(
                fm.fieldName().stringValue(),
                fm.fieldType().stringValue(),
                fm.flags().flagsMask()
            ));
        }

        // Detect simple `this.field = new SomeClass()` field initializers inside Mixin.<init>()V
        // so UNSAFE-allocated proxy instances lazily initialize them cleanly on first getfield!
        Map<String, String> defaultInit = extractDefaultCtorFieldInits(cm, mixinInternal);

        List<MethodSpec> methods = new ArrayList<>();
        for (MethodModel mm : cm.methods()) {
            String mName = mm.methodName().stringValue();
            if ("<init>".equals(mName) || "<clinit>".equals(mName)) continue;
            if (mm.flags().has(AccessFlag.STATIC) || mm.flags().has(AccessFlag.ABSTRACT) || mm.flags().has(AccessFlag.SYNTHETIC)) continue;
            if (!mm.flags().has(AccessFlag.PUBLIC)) continue;
            if (hasMixinInjectionOrShadowAnnotation(methodAnnotations(mm))) continue;
            if (mm.code().isEmpty()) continue;
            methods.add(new MethodSpec(mName, mm.methodType().stringValue(), mm.flags().flagsMask(), mixinBytes));
        }

        for (String target : targets) {
            if (awTable != null) {
                for (String iface : ifaces) {
                    awTable.injectInterface(target, iface);
                }
            }
            interfaceWeavesByTarget
                .computeIfAbsent(target, k -> new ArrayList<>())
                .add(new InterfaceImplWeave(mixinInternal, target, ifaces, fields, methods, defaultInit));
            NativeBridge.logInfo(
                "[MixinWeaver] " + modId + ": interface impl " + mixinInternal + " -> " + target
                    + " implements " + ifaces + " (" + fields.size() + " field(s), " + methods.size() + " method(s))"
            );
        }
    }

    private static List<Annotation> fieldAnnotations(FieldModel fm) {
        List<Annotation> list = new ArrayList<>();
        for (var attr : fm.attributes()) {
            if (attr instanceof RuntimeVisibleAnnotationsAttribute rva) list.addAll(rva.annotations());
            if (attr instanceof RuntimeInvisibleAnnotationsAttribute ria) list.addAll(ria.annotations());
        }
        return list;
    }

    private static boolean hasMixinShadowOrExcludedAnnotation(List<Annotation> anns) {
        for (Annotation ann : anns) {
            String d = ann.className().stringValue();
            if (d.equals("Lorg/spongepowered/asm/mixin/Shadow;")) return true;
        }
        return false;
    }

    private static boolean hasMixinInjectionOrShadowAnnotation(List<Annotation> anns) {
        for (Annotation ann : anns) {
            String d = ann.className().stringValue();
            if (d.equals("Lorg/spongepowered/asm/mixin/Shadow;")
                || d.equals("Lorg/spongepowered/asm/mixin/Overwrite;")
                || d.startsWith("Lorg/spongepowered/asm/mixin/injection/")
                || d.startsWith("Lorg/spongepowered/asm/mixin/gen/")) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, String> extractDefaultCtorFieldInits(ClassModel cm, String mixinInternal) {
        Map<String, String> out = new HashMap<>();
        for (MethodModel mm : cm.methods()) {
            if (!"<init>".equals(mm.methodName().stringValue()) || !"()V".equals(mm.methodType().stringValue())) continue;
            if (mm.code().isEmpty()) continue;
            String lastNew = null;
            boolean sawNoArgInit = false;
            for (CodeElement el : mm.code().get().elementList()) {
                if (el instanceof NewObjectInstruction noi) {
                    lastNew = noi.className().asInternalName();
                    sawNoArgInit = false;
                } else if (el instanceof InvokeInstruction ii
                    && ii.opcode() == Opcode.INVOKESPECIAL
                    && "<init>".equals(ii.name().stringValue())
                    && "()V".equals(ii.type().stringValue())
                    && ii.owner().asInternalName().equals(lastNew)) {
                    sawNoArgInit = true;
                } else if (el instanceof FieldInstruction fi
                    && fi.opcode() == Opcode.PUTFIELD
                    && fi.owner().asInternalName().equals(mixinInternal)
                    && sawNoArgInit && lastNew != null) {
                    out.put(fi.name().stringValue(), lastNew);
                    lastNew = null;
                    sawNoArgInit = false;
                }
            }
        }
        return out;
    }

    private byte[] weaveAccessorsAndInvokers(String internalName, byte[] bytecode) {
        List<AccessorWeave> staticWeaves = staticWeavesByMixin.get(internalName);
        List<AccessorWeave> instanceWeaves = instanceWeavesByTarget.get(internalName);
        List<InterfaceImplWeave> ifaceWeaves = interfaceWeavesByTarget.get(internalName);
        List<TickInjectWeave> tickWeaves = tickWeavesByTarget.get(internalName);
        boolean hasStatic = staticWeaves != null && !staticWeaves.isEmpty();
        boolean hasInstance = instanceWeaves != null && !instanceWeaves.isEmpty();
        boolean hasIface = ifaceWeaves != null && !ifaceWeaves.isEmpty();
        boolean hasTick = tickWeaves != null && !tickWeaves.isEmpty();
        if (!hasStatic && !hasInstance && !hasIface && !hasTick) {
            return bytecode;
        }
        try {
            ClassFile cf = ClassFile.of();
            ClassModel model = cf.parse(bytecode);
            Set<String> existingFields = new HashSet<>();
            for (FieldModel fm : model.fields()) {
                existingFields.add(fm.fieldName().stringValue() + ":" + fm.fieldType().stringValue());
            }
            Set<String> existingMethods = new HashSet<>();
            for (MethodModel mm : model.methods()) {
                existingMethods.add(mm.methodName().stringValue() + mm.methodType().stringValue());
            }
            return cf.transformClass(model, new java.lang.classfile.ClassTransform() {
                @Override
                public void accept(java.lang.classfile.ClassBuilder builder, java.lang.classfile.ClassElement element) {
                    if (hasStatic && element instanceof MethodModel mm) {
                        String mName = mm.methodName().stringValue();
                        String mDesc = mm.methodType().stringValue();
                        for (AccessorWeave w : staticWeaves) {
                            if (w.stubMethodName().equals(mName) && w.stubMethodDesc().equals(mDesc)) {
                                builder.withMethodBody(
                                    mm.methodName(),
                                    mm.methodType(),
                                    mm.flags().flagsMask(),
                                    cb -> emitAccessorOrInvokerBody(cb, w)
                                );
                                return;
                            }
                        }
                    }
                    builder.with(element);
                }

                @Override
                public void atEnd(java.lang.classfile.ClassBuilder builder) {
                    if (hasInstance) {
                        for (AccessorWeave w : instanceWeaves) {
                            String key = w.stubMethodName() + w.stubMethodDesc();
                            if (existingMethods.add(key)) {
                                builder.withMethodBody(
                                    w.stubMethodName(),
                                    MethodTypeDesc.ofDescriptor(w.stubMethodDesc()),
                                    AccessFlag.PUBLIC.mask(),
                                    cb -> emitAccessorOrInvokerBody(cb, w)
                                );
                            }
                        }
                    }
                    if (hasIface) {
                        ClassDesc targetDesc = ClassDesc.ofInternalName(internalName);
                        for (InterfaceImplWeave iw : ifaceWeaves) {
                            for (FieldSpec fs : iw.fields()) {
                                String fKey = fs.name() + ":" + fs.desc();
                                if (existingFields.add(fKey)) {
                                    // Strip ACC_FINAL so lazy default-ctor initialization in woven getters/methods
                                    // never throws IllegalAccessError on Unsafe-allocated proxies.
                                    builder.withField(fs.name(), ClassDesc.ofDescriptor(fs.desc()), fs.flags() & ~AccessFlag.FINAL.mask());
                                }
                            }
                            for (MethodSpec ms : iw.methods()) {
                                String mKey = ms.name() + ms.desc();
                                if (!existingMethods.add(mKey)) continue;
                                ClassModel mixinCm = cf.parse(ms.mixinClassBytes());
                                for (MethodModel srcMm : mixinCm.methods()) {
                                    if (!srcMm.methodName().stringValue().equals(ms.name())
                                        || !srcMm.methodType().stringValue().equals(ms.desc())
                                        || srcMm.code().isEmpty()) {
                                        continue;
                                    }
                                    CodeModel srcCode = srcMm.code().get();
                                    MethodTypeDesc mtd = MethodTypeDesc.ofDescriptor(ms.desc());
                                    if (hasMixinCapturingInvokeDynamic(srcCode, iw.mixinInternal())) {
                                        builder.withMethodBody(
                                            ms.name(),
                                            mtd,
                                            ms.flags(),
                                            cb -> emitDefaultReturn(cb, mtd.returnType())
                                        );
                                    } else {
                                        builder.withMethodBody(
                                            ms.name(),
                                            mtd,
                                            ms.flags(),
                                            cb -> copyRemappedMethodCode(cb, srcCode, iw.mixinInternal(), targetDesc, iw.defaultCtorInitByField())
                                        );
                                    }
                                    break;
                                }
                            }
                        }
                    }
                    if (hasTick) {
                        ClassDesc targetDesc = ClassDesc.ofInternalName(internalName);
                        for (TickInjectWeave tw : tickWeaves) {
                            String mKey = tw.wovenMethodName() + tw.desc();
                            if (!existingMethods.add(mKey)) continue;
                            ClassModel mixinCm = cf.parse(tw.mixinClassBytes());
                            for (MethodModel srcMm : mixinCm.methods()) {
                                if (!srcMm.methodName().stringValue().equals(tw.originalMethodName())
                                    || !srcMm.methodType().stringValue().equals(tw.desc())
                                    || srcMm.code().isEmpty()) {
                                    continue;
                                }
                                CodeModel srcCode = srcMm.code().get();
                                MethodTypeDesc mtd = MethodTypeDesc.ofDescriptor(tw.desc());
                                if (!hasMixinCapturingInvokeDynamic(srcCode, tw.mixinInternal())) {
                                    builder.withMethodBody(
                                        tw.wovenMethodName(),
                                        mtd,
                                        AccessFlag.PUBLIC.mask(),
                                        cb -> copyRemappedMethodCode(cb, srcCode, tw.mixinInternal(), targetDesc, tw.defaultInit())
                                    );
                                }
                                break;
                            }
                        }
                    }
                }
            });
        } catch (Throwable t) {
            NativeBridge.logWarn("[MixinWeaver] Failed weaving " + internalName + ": " + t);
            return bytecode;
        }
    }

    private static boolean hasMixinCapturingInvokeDynamic(CodeModel code, String mixinInternal) {
        String mixinDesc = "L" + mixinInternal + ";";
        for (CodeElement el : code) {
            if (el instanceof InvokeDynamicInstruction idy && idy.type().stringValue().contains(mixinDesc)) {
                return true;
            }
            if (el instanceof InvokeInstruction ii && ii.owner().asInternalName().equals(mixinInternal)
                && ii.name().stringValue().startsWith("lambda$")) {
                return true;
            }
        }
        return false;
    }

    private static void emitDefaultReturn(CodeBuilder cb, ClassDesc retType) {
        String d = retType.descriptorString();
        switch (d) {
            case "V" -> cb.return_();
            case "Z", "B", "C", "S", "I" -> { cb.iconst_0(); cb.ireturn(); }
            case "J" -> { cb.lconst_0(); cb.lreturn(); }
            case "F" -> { cb.fconst_0(); cb.freturn(); }
            case "D" -> { cb.dconst_0(); cb.dreturn(); }
            default -> { cb.aconst_null(); cb.areturn(); }
        }
    }

    private static void copyRemappedMethodCode(
        CodeBuilder cb,
        CodeModel srcCode,
        String mixinInternal,
        ClassDesc targetDesc,
        Map<String, String> defaultInitByField
    ) {
        for (CodeElement el : srcCode) {
            if (el instanceof FieldInstruction fi && fi.owner().asInternalName().equals(mixinInternal)) {
                String fName = fi.name().stringValue();
                ClassDesc fType = ClassDesc.ofDescriptor(fi.type().stringValue());
                if (fi.opcode() == Opcode.GETFIELD && defaultInitByField.containsKey(fName)) {
                    ClassDesc initCls = ClassDesc.ofInternalName(defaultInitByField.get(fName));
                    Label nonNull = cb.newLabel();
                    cb.dup();
                    cb.getfield(targetDesc, fName, fType);
                    cb.dup();
                    cb.ifnonnull(nonNull);
                    cb.pop();
                    cb.dup();
                    cb.new_(initCls);
                    cb.dup();
                    cb.invokespecial(initCls, "<init>", MethodTypeDesc.of(ClassDesc.ofDescriptor("V")));
                    cb.dup_x1();
                    cb.putfield(targetDesc, fName, fType);
                    cb.labelBinding(nonNull);
                    cb.swap();
                    cb.pop();
                } else {
                    cb.fieldAccess(fi.opcode(), targetDesc, fName, fType);
                }
            } else if (el instanceof InvokeInstruction ii && ii.owner().asInternalName().equals(mixinInternal)) {
                cb.invoke(
                    ii.opcode(),
                    targetDesc,
                    ii.name().stringValue(),
                    MethodTypeDesc.ofDescriptor(ii.type().stringValue()),
                    ii.isInterface()
                );
            } else {
                cb.with(el);
            }
        }
    }

    private static void emitAccessorOrInvokerBody(CodeBuilder cb, AccessorWeave w) {
        ClassDesc ownerDesc = ClassDesc.ofInternalName(w.targetClass());
        MethodTypeDesc stubMtd = MethodTypeDesc.ofDescriptor(w.stubMethodDesc());
        if (w.isInvoker()) {
            boolean isCtor = "<init>".equals(w.targetMemberName());
            MethodTypeDesc targetMtd = MethodTypeDesc.ofDescriptor(w.targetMemberDesc());
            int slot = 0;
            if (isCtor) {
                cb.new_(ownerDesc);
                cb.dup();
            } else if (!w.isStatic()) {
                cb.aload(0);
                slot = 1;
            }
            for (int i = 0; i < stubMtd.parameterCount(); i++) {
                TypeKind tk = TypeKind.from(stubMtd.parameterType(i));
                cb.loadLocal(tk, slot);
                slot += tk.slotSize();
            }
            if (isCtor) {
                cb.invokespecial(ownerDesc, "<init>", targetMtd);
                cb.areturn();
            } else if (w.isStatic()) {
                cb.invokestatic(ownerDesc, w.targetMemberName(), targetMtd);
                emitReturn(cb, stubMtd.returnType());
            } else {
                cb.invokevirtual(ownerDesc, w.targetMemberName(), targetMtd);
                emitReturn(cb, stubMtd.returnType());
            }
        } else {
            ClassDesc fieldType = ClassDesc.ofDescriptor(w.targetMemberDesc());
            if (w.isStatic()) {
                if (w.isSetter()) {
                    cb.loadLocal(TypeKind.from(fieldType), 0);
                    cb.putstatic(ownerDesc, w.targetMemberName(), fieldType);
                    cb.return_();
                } else {
                    cb.getstatic(ownerDesc, w.targetMemberName(), fieldType);
                    emitReturn(cb, fieldType);
                }
            } else {
                cb.aload(0);
                if (w.isSetter()) {
                    cb.loadLocal(TypeKind.from(fieldType), 1);
                    cb.putfield(ownerDesc, w.targetMemberName(), fieldType);
                    cb.return_();
                } else {
                    cb.getfield(ownerDesc, w.targetMemberName(), fieldType);
                    emitReturn(cb, fieldType);
                }
            }
        }
    }

    private static void emitReturn(CodeBuilder cb, ClassDesc retType) {
        if ("V".equals(retType.descriptorString())) {
            cb.return_();
        } else {
            cb.return_(TypeKind.from(retType));
        }
    }

    private static String extractStringValue(Annotation ann, String key) {
        for (AnnotationElement el : ann.elements()) {
            if (key.equals(el.name().stringValue()) && el.value() instanceof AnnotationValue.OfString os) {
                return os.stringValue();
            }
        }
        return null;
    }

    private static String inferInvokerName(String stub) {
        String s = stub;
        if (s.startsWith("call") && s.length() > 4) s = s.substring(4);
        else if (s.startsWith("invoke") && s.length() > 6) s = s.substring(6);
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static String inferAccessorName(String stub) {
        String s = stub;
        if (s.startsWith("get") && s.length() > 3) s = s.substring(3);
        else if (s.startsWith("set") && s.length() > 3) s = s.substring(3);
        else if (s.startsWith("is") && s.length() > 2) s = s.substring(2);
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static String toVoidDescriptor(String methodDesc) {
        int rp = methodDesc.indexOf(')');
        return rp >= 0 ? methodDesc.substring(0, rp + 1) + "V" : methodDesc;
    }
}
