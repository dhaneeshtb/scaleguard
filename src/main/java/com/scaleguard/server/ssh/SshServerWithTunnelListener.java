package com.scaleguard.server.ssh;
import com.scaleguard.server.concurrent.VirtualThreads;
import com.scaleguard.server.ssh.tunnel.TunnelBook;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.session.SessionHeartbeatController;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.common.forward.PortForwardingEventListener;
import org.apache.sshd.server.shell.ProcessShellFactory;
import java.io.IOException;
import java.nio.file.Paths;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public class SshServerWithTunnelListener {
    private static final Logger logger = LoggerFactory.getLogger(SshServerWithTunnelListener.class);
    private static int sshPort = 2222;

    /** -Dscaleguard.ssh=false: don't start the SafeExpose SSH server at all (no port 2222). On by default. */
    public static boolean enabled() {
        return !"false".equalsIgnoreCase(com.scaleguard.server.http.utils.AppProperties.get("scaleguard.ssh").trim());
    }

    /** -Dscaleguard.ssh.shell=false: refuse interactive shell sessions; tunnels work the same. On by default. */
    static boolean shellEnabled() {
        return !"false".equalsIgnoreCase(com.scaleguard.server.http.utils.AppProperties.get("scaleguard.ssh.shell").trim());
    }

    /** The port tunnel clients connect to; reported by POST /tunnel so clients need no hard-coded port. */
    public static int port() {
        return sshPort;
    }
    public static void main(String[] args) throws IOException {
        startServer();
    }
    /** sshd property that turns its BouncyCastle crypto on or off. */
    static final String BC_ENABLED = "org.apache.sshd.security.provider.BC.enabled";

    /**
     * SSH uses the JDK's own crypto, not BouncyCastle: the single jar can't keep BouncyCastle's signature, and Oracle JDK /
     * GraalVM refuse an unsigned provider for key exchange ("JCE cannot authenticate the provider BC"), so every tunnel
     * failed there. The JDK has every algorithm sshd needs. -Dorg.apache.sshd.security.provider.BC.enabled=true restores BC.
     */
    public static void useJdkCrypto() {
        if (System.getProperty(BC_ENABLED) == null) System.setProperty(BC_ENABLED, "false");
    }

    public static void startServer() throws IOException {
        useJdkCrypto();   // before any sshd class reads its security settings
        VirtualThreads.submit("ssh-server", () -> {
            SshServer sshd = SshServer.setUpDefaultServer();
            sshd.setPort(sshPort);

            sshd.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(com.scaleguard.server.licencing.licensing.LicenceUtil.homeFile("hostkey.ser").toPath()));
            sshd.setPasswordAuthenticator((username, password, session) ->{
//                "user".equals(username) && "password".equals(password)
               TunnelBook.TunnelRecord tr =TunnelBook.getRecordByUserPassword(username,password);
               if(tr!=null){
                   TunnelBook.putSession(username,password,session);
               }
               return tr!=null;
            });
            if (shellEnabled()) sshd.setShellFactory(new ProcessShellFactory("/bin/sh", new String[]{"ls", "-i"}));
            else logger.info("SSH server: interactive shell off (scaleguard.ssh.shell=false)");
            sshd.setCommandFactory(new CommandFactory() {
                @Override
                public Command createCommand(org.apache.sshd.server.channel.ChannelSession channelSession, String s) throws IOException {
                    return null;
                }
            });
            sshd.setForwardingFilter(new MyForwardingFilter()); // Set your filter implementation
            // Listen for tunnel creation events
            sshd.addPortForwardingEventListener(new PortForwardingEventListener() {
                @Override
                public void establishedExplicitTunnel(Session session, SshdSocketAddress local,
                                                      SshdSocketAddress remote, boolean localForwarding,
                                                      SshdSocketAddress boundAddress, Throwable reason) {
                    if (reason == null) {
                        logger.info("Tunnel successfully created from {} to {}", local, remote);
                    } else {
                        logger.error("Tunnel creation failed: {}", reason.getMessage());
                    }
                }
            });

            try {

                sshd.start();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            logger.info("SSH Server started on port 2222");

            // Keep the server running
            try {
                Thread.sleep(Long.MAX_VALUE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

}
