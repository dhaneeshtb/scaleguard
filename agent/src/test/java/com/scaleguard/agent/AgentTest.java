package com.scaleguard.agent;

import org.junit.Test;

import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class AgentTest {

    /** Runs the rewritten HttpServlet of this API with real (checked) bytecode and returns the headers it set. */
    private static List<String> serve(String api, Class<?> appClass) throws Exception {
        String app = appClass.getName(), servlet = api + ".servlet.http.HttpServlet";
        ClassLoader rewritten = new ClassLoader(AgentTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(servlet) && !name.equals(app)) return super.loadClass(name, resolve);
                Class<?> c = findLoadedClass(name);
                if (c != null) return c;
                try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                    byte[] code = in.readAllBytes();
                    if (name.equals(servlet)) code = new ServletHeader().transform(this, name.replace('.', '/'), null, null, code);
                    return defineClass(name, code, 0, code.length);
                } catch (java.io.IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
            }
        };
        List<String> headers = new ArrayList<>();
        Class<?> request = Class.forName(api + ".servlet.http.HttpServletRequest"), response = Class.forName(api + ".servlet.http.HttpServletResponse");
        Object req = Proxy.newProxyInstance(rewritten, new Class[]{request}, (p, m, a) -> m.getName().equals("getMethod") ? "GET" : m.getReturnType() == long.class ? -1L : null);
        Object res = Proxy.newProxyInstance(rewritten, new Class[]{response}, (p, m, a) -> { headers.add(m.getName() + " " + List.of(a)); return null; });
        var constructor = rewritten.loadClass(app).getDeclaredConstructor();
        constructor.setAccessible(true);
        Object instance = constructor.newInstance();
        Method service = instance.getClass().getMethod("service", Class.forName(api + ".servlet.ServletRequest"), Class.forName(api + ".servlet.ServletResponse"));
        service.setAccessible(true);
        service.invoke(instance, req, res);
        try {       // not HTTP: must fail the way it always did
            Class<?> plain = Class.forName(api + ".servlet.ServletResponse");
            service.invoke(instance, req, Proxy.newProxyInstance(rewritten, new Class[]{plain}, (p, m, a) -> null));
            fail();
        } catch (InvocationTargetException e) {
            assertEquals("ServletException", e.getCause().getClass().getSimpleName());
        }
        return headers;
    }

    static class JakartaApp extends jakarta.servlet.http.HttpServlet {
        @Override
        protected void doGet(jakarta.servlet.http.HttpServletRequest q, jakarta.servlet.http.HttpServletResponse r) {
            r.setHeader("app", "answered");
        }
    }

    static class JavaxApp extends javax.servlet.http.HttpServlet {
        @Override
        protected void doGet(javax.servlet.http.HttpServletRequest q, javax.servlet.http.HttpServletResponse r) {
            r.setHeader("app", "answered");
        }
    }

    @Test
    public void addsTheHeaderInBothServletApis() throws Exception {
        Load.set(0.4, 0.5, 0.1, 2);
        String set = "setHeader [endpoint-load-metrics, TEXT application_utilization=0.46, cpu_utilization=0.4, mem_utilization=0.5, "
                + "named_metrics.gc_pause=0.1, named_metrics.lock_wait=2.0]";
        assertEquals(List.of(set, "setHeader [app, answered]"), serve("jakarta", JakartaApp.class));
        assertEquals(List.of(set, "setHeader [app, answered]"), serve("javax", JavaxApp.class));
    }

    @Test
    public void leavesOutWhatItDoesNotKnow() {
        Load.set(0.25, -1, 0, 0);
        assertEquals("TEXT application_utilization=0.25, cpu_utilization=0.25, named_metrics.gc_pause=0.0, named_metrics.lock_wait=0.0", Load.header());
        Load.set(Double.NaN, 0.5, 0, 0);
        assertEquals("TEXT", Load.header());
    }

    @Test
    public void countsOnlyCollectorsThatStopTheApplication() {
        for (String name : List.of("G1 Young Generation", "PS MarkSweep", "Copy", "ZGC Pauses", "ZGC Major Pauses", "Shenandoah Pauses"))
            assertTrue(name, Sampler.pauses(name));
        for (String name : List.of("G1 Concurrent GC", "ConcurrentMarkSweep", "ZGC", "ZGC Cycles", "ZGC Minor Cycles", "Shenandoah Cycles"))
            assertFalse(name, Sampler.pauses(name));
    }

    @Test
    public void leavesOtherClassesAndUnknownServletApisAlone() {
        assertNull(new ServletHeader().transform(null, "com/example/HttpServlet", null, null, new byte[]{1}));
        assertNull(new ServletHeader().transform(null, "jakarta/servlet/http/HttpServlet", null, null, new byte[]{1}));
    }
}
