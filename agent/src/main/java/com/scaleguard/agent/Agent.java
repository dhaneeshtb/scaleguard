package com.scaleguard.agent;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.util.jar.JarFile;

/**
 * Started by {@code -javaagent:scaleguard-agent.jar}: measures how busy this JVM and its machine are, and adds the result to
 * the application's HTTP responses, where ScaleGuard reads it. Opens no connection, and no port unless
 * {@code =profile=PORT} asks for one (see {@link Profiler}). Whatever goes wrong in here, the
 * application must run on as if the agent weren't there.
 */
public final class Agent {

    private Agent() { }

    public static void premain(String args, Instrumentation inst) {
        try {
            // Load must be found from the servlet API's class loader, whichever that is, so the JVM's own loader gets it.
            // Nothing before this line may touch the agent's other classes, or there would be two copies of them. And as this class
            // comes from another loader, it can only use what is public in them.
            inst.appendToBootstrapClassLoaderSearch(new JarFile(new File(
                    Agent.class.getProtectionDomain().getCodeSource().getLocation().toURI())));
            Sampler.start(inst);
            Sampler.allowProfiles(args);
        } catch (Throwable t) {
            System.err.println("ScaleGuard agent: not started, the application goes on without it: " + t);
        }
    }
}
