package com.scaleguard.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/**
 * Puts the load on HTTP responses: every servlet container (Tomcat, Jetty, Undertow; so Spring MVC as well) hands a request
 * to {@code HttpServlet.service(ServletRequest, ServletResponse)}, which here gets one more statement at its start:
 * {@code if (response instanceof HttpServletResponse) response.setHeader(Load.NAME, Load.header())}.
 */
final class ServletHeader implements ClassFileTransformer {

    @Override
    public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain domain, byte[] code) {
        if (!"jakarta/servlet/http/HttpServlet".equals(name) && !"javax/servlet/http/HttpServlet".equals(name)) return null;
        try {
            byte[] changed = rewrite(code, name.substring(0, name.indexOf("http/")));
            System.err.println("ScaleGuard agent: reporting load on HTTP responses");
            return changed;
        } catch (Throwable t) {
            System.err.println("ScaleGuard agent: can't report load, this servlet API is not supported: " + t);
            return null;    // leaves the class as it is
        }
    }

    /** @param api {@code jakarta/servlet/} or {@code javax/servlet/} */
    static byte[] rewrite(byte[] code, String api) {
        ClassReader reader = new ClassReader(code);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        String service = "(L" + api + "ServletRequest;L" + api + "ServletResponse;)V", response = api + "http/HttpServletResponse";
        boolean[] found = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String method, String descriptor, String signature, String[] exceptions) {
                MethodVisitor next = super.visitMethod(access, method, descriptor, signature, exceptions);
                if (!"service".equals(method) || !service.equals(descriptor)) return next;
                found[0] = true;
                return new MethodVisitor(Opcodes.ASM9, next) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        Label original = new Label();
                        visitVarInsn(Opcodes.ALOAD, 2);
                        visitTypeInsn(Opcodes.INSTANCEOF, response);
                        visitJumpInsn(Opcodes.IFEQ, original);
                        visitVarInsn(Opcodes.ALOAD, 2);
                        visitTypeInsn(Opcodes.CHECKCAST, response);
                        visitLdcInsn(Load.NAME);
                        visitMethodInsn(Opcodes.INVOKESTATIC, "com/scaleguard/agent/Load", "header", "()Ljava/lang/String;", false);
                        visitMethodInsn(Opcodes.INVOKEINTERFACE, response, "setHeader", "(Ljava/lang/String;Ljava/lang/String;)V", true);
                        visitLabel(original);
                        visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                    }
                };
            }
        }, 0);
        if (!found[0]) throw new IllegalStateException("HttpServlet has no service method");
        return writer.toByteArray();
    }
}
