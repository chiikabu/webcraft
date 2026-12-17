import java.io.*;
import java.util.*;
import java.util.jar.*;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;

public final class PatchViaVersion {
    private static final String[] STRIP_PREFIXES = {
        "META-INF/versions/",
        "assets/",
        "mcstructs/text/charwidths.bin",
        "com/viaversion/viaversion/commands/defaultsubs/",
        "com/viaversion/viaversion/util/PipelineUtil.class",
        "com/viaversion/viaversion/util/CipherUtil.class",
        "com/viaversion/viaversion/protocols/v1_12_2to1_13/data/BlockIdData",
        "com/viaversion/viaversion/libs/fastutil/",
        "com/viaversion/viaversion/libs/gson/",
        "com/viaversion/viaversion/libs/snakeyaml/"
    };

    private static boolean shouldStrip(String name) {
        if (name.startsWith("META-INF/") && !"META-INF/MANIFEST.MF".equals(name)) {
            return true;
        }
        for (String p : STRIP_PREFIXES) {
            if (name.startsWith(p)) return true;
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        File inJar = new File(args[0]);
        File outJar = new File(args[1]);
        File assetsDir = new File(args[2]);
        outJar.getParentFile().mkdirs();
        assetsDir.mkdirs();

        Remapper remapper = new Remapper() {
            @Override
            public String map(String name) {
                if (name.startsWith("com/viaversion/viaversion/libs/fastutil/")) {
                    return "it/unimi/dsi/fastutil/" + name.substring("com/viaversion/viaversion/libs/fastutil/".length());
                }
                if (name.startsWith("com/viaversion/viaversion/libs/gson/")) {
                    return "com/google/gson/" + name.substring("com/viaversion/viaversion/libs/gson/".length());
                }
                return name;
            }
        };

        try (JarFile jf = new JarFile(inJar);
             JarOutputStream jos = new JarOutputStream(new BufferedOutputStream(new FileOutputStream(outJar)))) {
            Enumeration<JarEntry> entries = jf.entries();
            while (entries.hasMoreElements()) {
                JarEntry je = entries.nextElement();
                String name = je.getName();
                if (je.isDirectory()) continue;
                if (name.startsWith("assets/viaversion/data/") || "mcstructs/text/charwidths.bin".equals(name)) {
                    String rel = name.startsWith("assets/") ? name.substring("assets/".length()) : name;
                    File dest = new File(assetsDir, rel);
                    dest.getParentFile().mkdirs();
                    try (InputStream is = jf.getInputStream(je);
                         OutputStream os = new BufferedOutputStream(new FileOutputStream(dest))) {
                        is.transferTo(os);
                    }
                    continue;
                }
                if (shouldStrip(name)) continue;

                byte[] bytes;
                try (InputStream is = jf.getInputStream(je)) {
                    bytes = is.readAllBytes();
                }
                if (name.endsWith(".class")) {
                    bytes = patchClass(name, bytes, remapper);
                }
                JarEntry outEntry = new JarEntry(name);
                jos.putNextEntry(outEntry);
                jos.write(bytes);
                jos.closeEntry();
            }
        }
    }

    private static byte[] patchClass(String name, byte[] raw, Remapper remapper) {
        Remapper effectiveRemapper = "com/viaversion/viaversion/connection/UserConnectionImpl.class".equals(name)
            ? new Remapper() {
                @Override public String map(String internalName) {
                    if ("java/util/SplittableRandom".equals(internalName)) return "java/util/Random";
                    return remapper.map(internalName);
                }
            }
            : remapper;

        boolean needFrames = "com/viaversion/viaversion/api/type/types/LongArrayType.class".equals(name)
            || "com/viaversion/viaversion/codec/hash/HashFunction.class".equals(name)
            || "com/viaversion/viaversion/util/Config.class".equals(name)
            || "com/viaversion/viaversion/protocol/ProtocolManagerImpl.class".equals(name);
        ClassReader cr = new ClassReader(raw);
        ClassWriter cw = new ClassWriter(needFrames ? ClassWriter.COMPUTE_FRAMES : 0) {
            @Override protected String getCommonSuperClass(String t1, String t2) {
                return "java/lang/Object";
            }
        };
        ClassVisitor cv = new ClassRemapper(cw, effectiveRemapper);
        if ("com/viaversion/viaversion/api/type/types/LongArrayType.class".equals(name)) {
            cv = patchLongArrayType(cv);
        } else if ("com/viaversion/viaversion/codec/hash/HashFunction.class".equals(name)) {
            cv = patchHashFunction(cv);
        } else if ("com/viaversion/viaversion/api/type/types/misc/TagType.class".equals(name)) {
            cv = patchTagType(cv);
        } else if ("com/viaversion/viaversion/util/Config.class".equals(name)) {
            cv = patchConfig(cv);
        } else if ("com/viaversion/viaversion/ViaManagerImpl.class".equals(name)) {
            cv = patchViaManagerImpl(cv);
        } else if ("com/viaversion/viaversion/commands/ViaCommandHandler.class".equals(name)) {
            cv = patchViaCommandHandler(cv);
        } else if ("com/viaversion/viaversion/protocol/ProtocolManagerImpl.class".equals(name)) {
            cv = patchProtocolManagerImpl(cv);
        }
        cr.accept(cv, ClassReader.EXPAND_FRAMES);
        return cw.toByteArray();
    }

    private static ClassVisitor patchLongArrayType(ClassVisitor next) {
        return new ClassVisitor(Opcodes.ASM9, next) {
            @Override public FieldVisitor visitField(int a, String n, String d, String s, Object v) {
                if ("LONG_BIG_ENDIAN".equals(n)) return null;
                return super.visitField(a, n, d, s, v);
            }
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                MethodVisitor mv = super.visitMethod(a, n, d, s, e);
                if ("<clinit>".equals(n)) {
                    mv.visitCode();
                    mv.visitInsn(Opcodes.RETURN);
                    mv.visitMaxs(0, 0);
                    mv.visitEnd();
                    return null;
                }
                if ("writeFixedLength".equals(n)) {
                    mv.visitCode();
                    Label loop = new Label();
                    Label end = new Label();
                    mv.visitInsn(Opcodes.ICONST_0);
                    mv.visitVarInsn(Opcodes.ISTORE, 2);
                    mv.visitLabel(loop);
                    mv.visitVarInsn(Opcodes.ILOAD, 2);
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    mv.visitInsn(Opcodes.ARRAYLENGTH);
                    mv.visitJumpInsn(Opcodes.IF_ICMPGE, end);
                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                    mv.visitVarInsn(Opcodes.ALOAD, 1);
                    mv.visitVarInsn(Opcodes.ILOAD, 2);
                    mv.visitInsn(Opcodes.LALOAD);
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "io/netty/buffer/ByteBuf", "writeLong", "(J)Lio/netty/buffer/ByteBuf;", false);
                    mv.visitInsn(Opcodes.POP);
                    mv.visitIincInsn(2, 1);
                    mv.visitJumpInsn(Opcodes.GOTO, loop);
                    mv.visitLabel(end);
                    mv.visitInsn(Opcodes.RETURN);
                    mv.visitMaxs(4, 3);
                    mv.visitEnd();
                    return null;
                }
                return mv;
            }
        };
    }

    private static ClassVisitor patchHashFunction(ClassVisitor next) {
        return new ClassVisitor(Opcodes.ASM9, next) {
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                MethodVisitor mv = super.visitMethod(a, n, d, s, e);
                if ("crc32c".equals(n) && "()Lcom/viaversion/viaversion/codec/hash/HashFunction;".equals(d)) {
                    mv.visitCode();
                    mv.visitTypeInsn(Opcodes.NEW, "com/viaversion/viaversion/codec/hash/FallbackCRC32C");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "com/viaversion/viaversion/codec/hash/FallbackCRC32C", "<init>", "()V", false);
                    mv.visitInsn(Opcodes.ARETURN);
                    mv.visitMaxs(2, 0);
                    mv.visitEnd();
                    return null;
                }
                return mv;
            }
        };
    }

    private static ClassVisitor patchTagType(ClassVisitor next) {
        return new ClassVisitor(Opcodes.ASM9, next) {
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                MethodVisitor mv = super.visitMethod(a, n, d, s, e);
                if ("<clinit>".equals(n)) {
                    mv.visitCode();
                    mv.visitInsn(Opcodes.ICONST_0);
                    mv.visitFieldInsn(Opcodes.PUTSTATIC, "com/viaversion/viaversion/api/type/types/misc/TagType", "USE_JAVA_DATA_IO", "Z");
                    mv.visitInsn(Opcodes.RETURN);
                    mv.visitMaxs(1, 0);
                    mv.visitEnd();
                    return null;
                }
                return mv;
            }
        };
    }

    private static ClassVisitor patchConfig(ClassVisitor next) {
        return new ClassVisitor(Opcodes.ASM9, next) {
            @Override public FieldVisitor visitField(int a, String n, String d, String s, Object v) {
                if ("YAML".equals(n)) return null;
                return super.visitField(a, n, d, s, v);
            }
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                MethodVisitor mv = super.visitMethod(a, n, d, s, e);
                if ("<clinit>".equals(n) || "lambda$static$0".equals(n)) {
                    if ("<clinit>".equals(n)) {
                        mv.visitCode();
                        mv.visitInsn(Opcodes.RETURN);
                        mv.visitMaxs(0, 0);
                        mv.visitEnd();
                    }
                    return null;
                }
                if ("loadConfig".equals(n) && d.endsWith(")Ljava/util/Map;")) {
                    mv.visitCode();
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Collections", "emptyMap", "()Ljava/util/Map;", false);
                    mv.visitInsn(Opcodes.ARETURN);
                    mv.visitMaxs(1, 3);
                    mv.visitEnd();
                    return null;
                }
                if ("save".equals(n) && d.endsWith(")V")) {
                    mv.visitCode();
                    mv.visitInsn(Opcodes.RETURN);
                    mv.visitMaxs(0, 3);
                    mv.visitEnd();
                    return null;
                }
                return mv;
            }
        };
    }

    private static ClassVisitor patchViaCommandHandler(ClassVisitor next) {
        return new ClassVisitor(Opcodes.ASM9, next) {
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                MethodVisitor mv = super.visitMethod(a, n, d, s, e);
                if ("<init>".equals(n) && "(Z)V".equals(d)) {
                    mv.visitCode();
                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                    mv.visitTypeInsn(Opcodes.NEW, "java/util/HashMap");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/HashMap", "<init>", "()V", false);
                    mv.visitFieldInsn(Opcodes.PUTFIELD, "com/viaversion/viaversion/commands/ViaCommandHandler", "commandMap", "Ljava/util/Map;");
                    mv.visitInsn(Opcodes.RETURN);
                    mv.visitMaxs(3, 2);
                    mv.visitEnd();
                    return null;
                }
                return mv;
            }
        };
    }

    private static ClassVisitor patchViaManagerImpl(ClassVisitor next) {
        return new ClassVisitor(Opcodes.ASM9, next) {
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                MethodVisitor mv = super.visitMethod(a, n, d, s, e);
                if ("checkJavaVersion".equals(n) || "unsupportedSoftwareWarning".equals(n)) {
                    mv.visitCode();
                    mv.visitInsn(Opcodes.RETURN);
                    mv.visitMaxs(0, 1);
                    mv.visitEnd();
                    return null;
                }
                if ("onServerLoaded".equals(n)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override public void visitMethodInsn(int op, String owner, String mn, String md, boolean itf) {
                            if ("com/viaversion/viaversion/update/UpdateUtil".equals(owner)) {
                                return;
                            }
                            super.visitMethodInsn(op, owner, mn, md, itf);
                        }
                    };
                }
                return mv;
            }
        };
    }

    private static ClassVisitor patchProtocolManagerImpl(ClassVisitor next) {
        return new ClassVisitor(Opcodes.ASM9, next) {
            @Override public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
                if ("lambda$new$0".equals(n)) return null;
                MethodVisitor mv = super.visitMethod(a, n, d, s, e);
                if ("registerProtocols".equals(n)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        private boolean seen26_2To26_3 = false;
                        private boolean stopped = false;
                        @Override public void visitTypeInsn(int op, String type) {
                            if (stopped) return;
                            if (op == Opcodes.NEW && "com/viaversion/viaversion/protocols/v26_2to26_3/Protocol26_2To26_3".equals(type)) {
                                seen26_2To26_3 = true;
                            }
                            super.visitTypeInsn(op, type);
                        }
                        @Override public void visitMethodInsn(int op, String owner, String mn, String md, boolean itf) {
                            if (stopped) return;
                            super.visitMethodInsn(op, owner, mn, md, itf);
                            if (seen26_2To26_3 && "registerProtocol".equals(mn)) {
                                super.visitInsn(Opcodes.RETURN);
                                stopped = true;
                            }
                        }
                        @Override public void visitInsn(int op) { if (!stopped) super.visitInsn(op); }
                        @Override public void visitIntInsn(int op, int o) { if (!stopped) super.visitIntInsn(op, o); }
                        @Override public void visitVarInsn(int op, int v) { if (!stopped) super.visitVarInsn(op, v); }
                        @Override public void visitFieldInsn(int op, String o, String fn, String fd) { if (!stopped) super.visitFieldInsn(op, o, fn, fd); }
                        @Override public void visitInvokeDynamicInsn(String in, String id, Handle bsm, Object... ba) { if (!stopped) super.visitInvokeDynamicInsn(in, id, bsm, ba); }
                        @Override public void visitJumpInsn(int op, Label l) { if (!stopped) super.visitJumpInsn(op, l); }
                        @Override public void visitLdcInsn(Object v) { if (!stopped) super.visitLdcInsn(v); }
                        @Override public void visitIincInsn(int v, int inc) { if (!stopped) super.visitIincInsn(v, inc); }
                        @Override public void visitLabel(Label l) { if (!stopped) super.visitLabel(l); }
                        @Override public void visitFrame(int t, int nl, Object[] l, int ns, Object[] s) { if (!stopped) super.visitFrame(t, nl, l, ns, s); }
                        @Override public void visitMaxs(int ms, int ml) { super.visitMaxs(0, 0); }
                    };
                }
                if ("<init>".equals(n)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        private boolean droppingExecutor = false;
                        @Override public void visitTypeInsn(int op, String type) {
                            if (op == Opcodes.NEW && "java/util/concurrent/ForkJoinPool".equals(type)) {
                                droppingExecutor = true;
                                super.visitInsn(Opcodes.ACONST_NULL);
                                return;
                            }
                            if (!droppingExecutor) super.visitTypeInsn(op, type);
                        }
                        @Override public void visitFieldInsn(int op, String owner, String fn, String fd) {
                            if (droppingExecutor && op == Opcodes.PUTFIELD && "mappingLoaderExecutor".equals(fn)) {
                                droppingExecutor = false;
                                super.visitFieldInsn(op, owner, fn, fd);
                                return;
                            }
                            if (!droppingExecutor) super.visitFieldInsn(op, owner, fn, fd);
                        }
                        @Override public void visitInsn(int op) { if (!droppingExecutor) super.visitInsn(op); }
                        @Override public void visitIntInsn(int op, int o) { if (!droppingExecutor) super.visitIntInsn(op, o); }
                        @Override public void visitVarInsn(int op, int v) { if (!droppingExecutor) super.visitVarInsn(op, v); }
                        @Override public void visitMethodInsn(int op, String o, String mn, String md, boolean itf) { if (!droppingExecutor) super.visitMethodInsn(op, o, mn, md, itf); }
                        @Override public void visitInvokeDynamicInsn(String in, String id, Handle bsm, Object... ba) { if (!droppingExecutor) super.visitInvokeDynamicInsn(in, id, bsm, ba); }
                        @Override public void visitLdcInsn(Object v) { if (!droppingExecutor) super.visitLdcInsn(v); }
                        @Override public void visitFrame(int t, int nl, Object[] l, int ns, Object[] s) { if (!droppingExecutor) super.visitFrame(t, nl, l, ns, s); }
                    };
                }
                if ("shutdownLoaderExecutor".equals(n)) {
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        private boolean dropNextShutdown = false;
                        @Override public void visitFieldInsn(int op, String owner, String fn, String fd) {
                            if (op == Opcodes.GETFIELD && "mappingLoaderExecutor".equals(fn)) {
                                super.visitInsn(Opcodes.POP);
                                dropNextShutdown = true;
                                return;
                            }
                            super.visitFieldInsn(op, owner, fn, fd);
                        }
                        @Override public void visitMethodInsn(int op, String owner, String mn, String md, boolean itf) {
                            if (dropNextShutdown && "shutdown".equals(mn)) {
                                dropNextShutdown = false;
                                return;
                            }
                            super.visitMethodInsn(op, owner, mn, md, itf);
                        }
                    };
                }
                return mv;
            }
        };
    }
}
