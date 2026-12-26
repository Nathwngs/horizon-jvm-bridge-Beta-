package dev.horizonjvm.hollow;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Parses standard Fabric Access Widener (v1 / v2) files and stores per-class rules
 * consumed by {@link BytecodeTransformer} using JDK 25 java.lang.classfile.
 */
public final class AccessWidenerTable {
    public static final class ClassRules {
        public boolean classAccessible;
        public boolean classExtendable;
        public final Set<String> accessibleFields = new HashSet<>();
        public final Set<String> mutableFields = new HashSet<>();
        public final Set<String> accessibleMethods = new HashSet<>();
        public final Set<String> extendableMethods = new HashSet<>();
        public final Set<String> injectedInterfaces = new java.util.LinkedHashSet<>();
    }

    private final Map<String, ClassRules> byInternalName = new HashMap<>();
    private int ruleCount = 0;

    public void parse(String sourceText) {
        if (sourceText == null || sourceText.isEmpty()) return;
        String[] lines = sourceText.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int comment = line.indexOf('#');
            if (comment >= 0) line = line.substring(0, comment);
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 3) continue;
            if ("accessWidener".equals(parts[0]) || "classTweaker".equals(parts[0])) continue;

            String access = parts[0];
            if (access.startsWith("transitive-")) {
                access = access.substring("transitive-".length());
            }
            if ("inject-interface".equals(access)) {
                String owner = parts[1].replace('.', '/');
                String iface = parts[2].replace('.', '/');
                int lt = iface.indexOf('<');
                if (lt > 0) iface = iface.substring(0, lt);
                if (!owner.isEmpty() && !iface.isEmpty()) {
                    byInternalName.computeIfAbsent(owner, k -> new ClassRules()).injectedInterfaces.add(iface);
                    ruleCount++;
                }
                continue;
            }
            String targetKind = parts[1];
            String owner = parts[2].replace('.', '/');
            ClassRules rules = byInternalName.computeIfAbsent(owner, k -> new ClassRules());

            switch (targetKind) {
                case "class" -> {
                    if ("accessible".equals(access)) {
                        rules.classAccessible = true;
                        ruleCount++;
                    } else if ("extendable".equals(access)) {
                        rules.classAccessible = true;
                        rules.classExtendable = true;
                        ruleCount++;
                    }
                }
                case "field" -> {
                    if (parts.length >= 5) {
                        String key = parts[3] + ":" + parts[4];
                        if ("accessible".equals(access)) {
                            rules.classAccessible = true;
                            rules.accessibleFields.add(key);
                            ruleCount++;
                        } else if ("mutable".equals(access)) {
                            rules.classAccessible = true;
                            rules.accessibleFields.add(key);
                            rules.mutableFields.add(key);
                            ruleCount++;
                        }
                    }
                }
                case "method" -> {
                    if (parts.length >= 5) {
                        String key = parts[3] + parts[4];
                        if ("accessible".equals(access)) {
                            rules.classAccessible = true;
                            rules.accessibleMethods.add(key);
                            ruleCount++;
                        } else if ("extendable".equals(access)) {
                            rules.classAccessible = true;
                            rules.classExtendable = true;
                            rules.accessibleMethods.add(key);
                            rules.extendableMethods.add(key);
                            ruleCount++;
                        }
                    }
                }
                default -> {}
            }
        }
    }

    public ClassRules rulesFor(String internalName) {
        return byInternalName.get(internalName);
    }

    public boolean hasRulesFor(String internalName) {
        return byInternalName.containsKey(internalName);
    }

    public int ruleCount() {
        return ruleCount;
    }

    public void widenMethod(String ownerInternal, String methodName, String methodDesc) {
        ClassRules r = byInternalName.computeIfAbsent(ownerInternal, k -> new ClassRules());
        r.classAccessible = true;
        if (r.accessibleMethods.add(methodName + methodDesc)) {
            ruleCount++;
        }
    }

    public void widenField(String ownerInternal, String fieldName, String fieldDesc, boolean mutable) {
        ClassRules r = byInternalName.computeIfAbsent(ownerInternal, k -> new ClassRules());
        r.classAccessible = true;
        String key = fieldName + ":" + fieldDesc;
        if (r.accessibleFields.add(key)) ruleCount++;
        if (mutable && r.mutableFields.add(key)) ruleCount++;
    }

    public void injectInterface(String ownerInternal, String ifaceInternal) {
        ClassRules r = byInternalName.computeIfAbsent(ownerInternal, k -> new ClassRules());
        if (r.injectedInterfaces.add(ifaceInternal)) {
            ruleCount++;
        }
    }

    /**
     * Parses NeoForge `accesstransformer.cfg` lines (`public[-f] pkg.Class [field | method(desc)ret | * | *()]`)
     * into the shared visibility widening table used by {@link BytecodeTransformer}.
     */
    public void parseNeoForgeAccessTransformer(String sourceText) {
        if (sourceText == null || sourceText.isEmpty()) return;
        for (String rawLine : sourceText.split("\\R")) {
            int comment = rawLine.indexOf('#');
            String line = (comment >= 0 ? rawLine.substring(0, comment) : rawLine).trim();
            if (line.isEmpty()) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 2) continue;

            String mod = parts[0];
            boolean removeFinal = mod.endsWith("-f");
            String vis = removeFinal ? mod.substring(0, mod.length() - 2) : mod;
            if (!"public".equals(vis) && !"protected".equals(vis) && !"default".equals(vis)) continue;

            String owner = parts[1].replace('.', '/');
            ClassRules rules = byInternalName.computeIfAbsent(owner, k -> new ClassRules());

            if (parts.length == 2) {
                rules.classAccessible = true;
                if (removeFinal) rules.classExtendable = true;
                ruleCount++;
                int dollar = owner.indexOf('$');
                if (dollar > 0) {
                    byInternalName.computeIfAbsent(owner.substring(0, dollar), k -> new ClassRules()).classAccessible = true;
                }
            } else {
                String member = parts[2];
                rules.classAccessible = true;
                if ("*".equals(member)) {
                    rules.accessibleFields.add("*");
                    if (removeFinal) rules.mutableFields.add("*");
                    ruleCount++;
                } else if ("*()".equals(member)) {
                    rules.accessibleMethods.add("*()");
                    if (removeFinal) {
                        rules.classExtendable = true;
                        rules.extendableMethods.add("*()");
                    }
                    ruleCount++;
                } else if (member.contains("(")) {
                    rules.accessibleMethods.add(member);
                    if (removeFinal) {
                        rules.classExtendable = true;
                        rules.extendableMethods.add(member);
                    }
                    ruleCount++;
                } else {
                    rules.accessibleFields.add(member);
                    if (removeFinal) rules.mutableFields.add(member);
                    ruleCount++;
                }
            }
        }
    }
}
