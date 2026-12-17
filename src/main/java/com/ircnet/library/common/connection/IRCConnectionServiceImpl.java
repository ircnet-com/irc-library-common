package com.ircnet.library.common.connection;

import com.ircnet.library.common.SettingConstants;
import com.ircnet.library.common.SettingService;
import com.ircnet.library.common.configuration.ConfigurationModel;
import com.ircnet.library.common.configuration.IRCServerModel;
import com.ircnet.library.common.configuration.ServerModel;
import com.ircnet.library.common.connection.ssl.SSLProvider;
import com.ircnet.library.common.connection.ssl.ExpiredCertificateSSLContext;
import com.ircnet.library.common.event.*;
import com.ircnet.library.common.parser.Parser;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.security.GeneralSecurityException;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

public abstract class IRCConnectionServiceImpl implements IRCConnectionService {
    private static final Logger LOGGER = LoggerFactory.getLogger(IRCConnectionServiceImpl.class);

    protected final EventBus eventBus;
    protected final Parser parser;
    protected final SettingService settingService;
    protected final ResolveService resolveService;
    protected final ConnectionStatusChangedHandler connectionStatusChangedHandler;

    public IRCConnectionServiceImpl(EventBus eventBus, Parser parser,
                                    SettingService settingService, ResolveService resolveService,
                                    ConnectionStatusChangedHandler connectionStatusChangedHandler) {
        this.eventBus = eventBus;
        this.parser = parser;
        this.settingService = settingService;
        this.resolveService = resolveService;
        this.connectionStatusChangedHandler = connectionStatusChangedHandler;
    }

    @Override
    public void run(IRCConnection ircConnection)  {
        run(new ArrayList<>(Collections.singletonList(ircConnection)));
    }

    @Override
    public void run(List<? extends IRCConnection> ircConnections)  {
        long lastTimeMillis = System.currentTimeMillis();

        Selector selector;

        try {
            selector = Selector.open();
        } catch (IOException e) {
            LOGGER.error("Failed to open selector", e);
            return;
        }

        while(true) {
            Instant iterationBegin = Instant.now();
            long now = System.currentTimeMillis();

            try {
                if (selector.select(300) > 0) {
                    processReadySet(selector.selectedKeys());
                }
            }
            catch (Exception e) {
                LOGGER.error("An error occurred", e);
            }

            Iterator<? extends IRCConnection> iterator = ircConnections.iterator();

            while(iterator.hasNext()) {
                IRCConnection ircConnection = iterator.next();

                if(ircConnection.isAborted()) {
                    LOGGER.info("Terminating connection for {}", ircConnection.getConfiguration().getUserId());
                    if (ircConnection.getConnectionStatus() != ConnectionStatus.DISCONNECTED) {
                        disconnect(ircConnection);
                    }
                    iterator.remove();
                    continue;
                }

                try {
                    if (now - lastTimeMillis >= 1000) {
                        afterOneSecond(ircConnection);
                    }

                    processClientIteration(ircConnection, selector);
                }
                catch (Exception e) {
                    LOGGER.error("An error occurred", e);
                }
            }

            if (now - lastTimeMillis >= 1000) {
                lastTimeMillis = System.currentTimeMillis();
            }

            Instant iterationEnd = Instant.now();
            long secondsElapsed = Duration.between(iterationBegin, iterationEnd).toMillis() / 1000;

            if(secondsElapsed >= 5) {
                LOGGER.warn("Iteration took {} seconds", secondsElapsed);
            }
        }
    }

    protected void processClientIteration(IRCConnection ircConnection, Selector selector) throws IOException {
        long now = System.currentTimeMillis();
        ircConnection.setLastProcessClientIteration(now);

        // Connect
        if (!ircConnection.isAborted() && ircConnection.getConfiguration().isAutoConnectEnabled() && ircConnection.getConnectionStatus() == ConnectionStatus.DISCONNECTED) {
            if (new Date().getTime() >= ircConnection.getNextConnectAttempt().getTime()) {
                connect(ircConnection);

                if (ircConnection.getSocketChannel() != null && ircConnection.getSocketChannel().isOpen()) {
                    SelectionKey selectionKey = ircConnection.getSocketChannel().register(selector, SelectionKey.OP_CONNECT);
                    selectionKey.attach(ircConnection);
                    // A non-blocking connect can also complete immediately.
                    if (ircConnection.getSocketChannel().isConnected()) {
                        try {
                            onTcpConnected(ircConnection, selectionKey);
                        } catch (IOException | RuntimeException e) {
                            connectionFailed(ircConnection, selectionKey, e);
                        }
                    }
                }
            }
        }

        // Timeout for connect and registration
        if (ircConnection.getConnectionStatus() == ConnectionStatus.CONNECTING) {
            if (now - ircConnection.getConnectTime().getTime() >= settingService.findInteger(SettingConstants.CONNECT_TIMEOUT, SettingConstants.CONNECT_TIMEOUT_DEFAULT) * 1000) {
                LOGGER.info("Connect timed out");
                disconnect(ircConnection);
            }

            return;
        }

        if (ircConnection.getConnectionStatus() == ConnectionStatus.CONNECTION_ESTABLISHED) {
            if (now - ircConnection.getConnectTime().getTime() >= settingService.findInteger(SettingConstants.REGISTRATION_TIMEOUT, SettingConstants.REGISTRATION_TIMEOUT_DEFAULT) * 1000) {
                LOGGER.info("Registration timeout - disconnecting");
                disconnect(ircConnection);
            }

            return;
        }

        if (ircConnection.getConnectionStatus() == ConnectionStatus.REGISTERED) {
            int maxLagBeforeDisconnect = settingService.findInteger(SettingConstants.MAX_LAG_BEFORE_DISCONNECT, SettingConstants.MAX_LAG_BEFORE_DISCONNECT_DEFAULT);

            if (maxLagBeforeDisconnect != 0 && getLag(ircConnection) >= maxLagBeforeDisconnect) {
                LOGGER.info("Disconnecting after lag of {} seconds", maxLagBeforeDisconnect);
                resetLagCheck(ircConnection);
                disconnect(ircConnection);
                return;
            }
        }

        sendQueuedMessages(ircConnection);

        if (shouldPerformLagCheck(ircConnection)) {
            checkLag(ircConnection);
        }
    }

    protected void afterOneSecond(IRCConnection ircConnection) {
    }

    protected void sendQueuedMessages(IRCConnection connection) {
    }

    protected void processReadySet(Set readySet) {
        Iterator iterator = readySet.iterator();
        while (iterator.hasNext()) {
            SelectionKey key = (SelectionKey) iterator.next();
            // Remove even on disconnect or an exception.
            iterator.remove();
            SocketChannel sc = (SocketChannel) key.channel();
            IRCConnection ircConnection = (IRCConnection) key.attachment();
            if (ircConnection == null) {
                key.cancel();
                try {
                    sc.close();
                } catch (IOException e) {
                    LOGGER.debug("Could not close socket", e);
                }
                continue;
            }
            if (!key.isValid() || ircConnection.getSocketChannel() != sc) {
                key.cancel();
                continue;
            }

            try {
                if (key.isConnectable()) {
                    if (sc.isConnectionPending() && !sc.finishConnect()) {
                        continue;
                    }
                    onTcpConnected(ircConnection, key);
                    continue;
                }

                if (ircConnection.isSSL()) {
                    // Encrypted connections must never fall through to the raw reader.
                    if (!processSSLInput(ircConnection)) {
                        throw new SSLException("TLS transport not initialized");
                    }
                    continue;
                }

                if (key.isReadable()) {
                    ByteBuffer bb = ByteBuffer.allocate(1024);
                    int count = sc.read(bb);
                    if (count < 0) {
                        disconnect(ircConnection);
                    } else if (count > 0) {
                        bb.flip();
                        processInput(ircConnection, bb);
                    }
                }
            } catch (IOException | RuntimeException e) {
                connectionFailed(ircConnection, key, e);
            }
        }
    }

    private void onTcpConnected(IRCConnection connection, SelectionKey key) throws IOException {
        key.interestOps(SelectionKey.OP_READ);
        if (connection.isSSL()) {
            setupSSL(connection, key);
        } else {
            onConnectionEstablished(connection);
        }
    }

    private void connectionFailed(IRCConnection connection, SelectionKey key, Exception error) {
        LOGGER.debug("Connection I/O failed", error);
        key.cancel();
        if (connection.getSocketChannel() == key.channel()) {
            disconnect(connection);
        }
    }

    protected void processInput(IRCConnection ircConnection, ByteBuffer bb) {
        ByteBuffer data = bb.asReadOnlyBuffer();
        byte[] bytes = new byte[data.remaining()];
        data.get(bytes);
        String input = new String(bytes).replace("\u0000", "");

        String parsableInput;

        if(!StringUtils.isEmpty(ircConnection.getIncompleteLine())) {
            parsableInput = ircConnection.getIncompleteLine() + input;
            ircConnection.setIncompleteLine("");
        }
        else {
            parsableInput = input;
        }

        String[] lines = parsableInput.split("\r\n");

        boolean hasRest = !parsableInput.endsWith("\r\n");

        for (int i = 0; i < lines.length; i++) {
            if (i < lines.length - 1 || !hasRest) {
                onLineReceived(ircConnection, lines[i]);
            }
        }

        if (hasRest)
            ircConnection.setIncompleteLine(lines[lines.length - 1]);
    }

    protected void setupSSL(IRCConnection ircConnection, SelectionKey key) throws IOException {
        ServerModel server = ircConnection.getCurrentServer();
        final SSLEngine engine;
        try {
            SSLContext context;
            if (server.isSslAllowExpiredCertificate()) {
                context = ExpiredCertificateSSLContext.create();
                LOGGER.warn("Expired TLS server certificate exception enabled for {}:{}",
                        server.getAddress(), server.getPort());
            } else {
                context = getSSLContext();
            }
            engine = context.createSSLEngine(server.getAddress(), server.getPort());
        } catch (GeneralSecurityException e) {
            throw new SSLException("Failed to initialize TLS context", e);
        }
        engine.setUseClientMode(true);
        SSLParameters parameters = engine.getSSLParameters();
        // Use the configured hostname, not the resolved IP, to verify the peer.
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        engine.setSSLParameters(parameters);

        SSLProvider ssl = new SSLProvider(key, engine) {
            @Override
            public void onSuccess() {
                LOGGER.debug("TLS handshake completed: {} / {}", engine.getSession().getProtocol(),
                        engine.getSession().getCipherSuite());
                onConnectionEstablished(ircConnection);
            }

            @Override
            public void onInput(ByteBuffer decrypted) {
                IRCConnectionServiceImpl.this.processInput(ircConnection, decrypted);
            }
        };
        // Install the transport before starting I/O or invoking registration callbacks.
        ircConnection.setSsl(ssl);
        ssl.process(false);
    }

    protected SSLContext getSSLContext() throws NoSuchAlgorithmException {
        return SSLContext.getDefault();
    }

    @Override
    public void connect(IRCConnection connection) throws IOException {
        ConnectionStatus oldConnectionStatus = connection.getConnectionStatus();
        ConfigurationModel configurationModel = connection.getConfigurationModel();
        IRCServerModel server = findRandomIRCServer(configurationModel);
        connection.setCurrentServer(server);
        connection.setSSL(server.isSsl());
        connection.setSsl(null);
        EventContext<IRCConnection> eventContext = new EventContext<>(connection, null);
        InetAddress inetAddress;

        try {
            inetAddress = resolveService.resolve(server);
        }
        catch (Exception e) {
            LOGGER.error("Failed to resolve {} protocol: {}", server.getAddress(), server.getProtocol());
            connectionStatusChangedHandler.onDisconnect(connection, oldConnectionStatus);
            eventBus.publishEvent(ConnectionStatusChangedEvent.builder()
                    .context(eventContext)
                    .oldStatus(oldConnectionStatus)
                    .newStatus(connection.getConnectionStatus())
                    .build());
            return;
        }

        InetSocketAddress inetSocketAddress = new InetSocketAddress(inetAddress, server.getPort());
        LOGGER.info("Connecting to {} ({}) port {}", server.getAddress(), inetSocketAddress.getAddress().getHostAddress(), server.getPort());

        connection.setSocketChannel(SocketChannel.open());
        connection.getSocketChannel().configureBlocking(false);

        if(!StringUtils.isBlank(configurationModel.getLocalAddress())) {
            connection.getSocketChannel().bind(new InetSocketAddress(configurationModel.getLocalAddress(), 0));
        }

        connection.setConnectTime(new Date());
        connection.getSocketChannel().connect(inetSocketAddress);
        connection.setConnectionStatus(ConnectionStatus.CONNECTING);
        connectionStatusChangedHandler.onConnecting(connection);
        eventBus.publishEvent(ConnectionStatusChangedEvent.builder()
                .context(eventContext)
                .oldStatus(oldConnectionStatus)
                .newStatus(connection.getConnectionStatus())
                .build());
    }

    @Override
    public void onConnectionEstablished(IRCConnection connection) {
        // TCP alone is not an established IRC transport when TLS is requested.
        SSLProvider ssl = connection.getSsl();
        if (connection.isSSL() && (ssl == null || !ssl.isHandshakeComplete())) {
            return;
        }
        ConnectionStatus oldConnectionStatus = connection.getConnectionStatus();
        if (oldConnectionStatus != ConnectionStatus.CONNECTING) {
            return;
        }
        connection.setConnectionStatus(ConnectionStatus.CONNECTION_ESTABLISHED);
        EventContext<IRCConnection> eventContext = new EventContext<>(connection, null);
        connectionStatusChangedHandler.onConnectionEstablished(connection);
        eventBus.publishEvent(ConnectionStatusChangedEvent.builder()
                .context(eventContext)
                .oldStatus(oldConnectionStatus)
                .newStatus(connection.getConnectionStatus())
                .build());
    }

    @Override
    public void onDisconnect(IRCConnection connection, String message) {
        ConnectionStatus oldConnectionStatus = connection.getConnectionStatus();
        connection.setSsl(null);
        connection.setIncompleteLine(null);
        if (oldConnectionStatus == ConnectionStatus.DISCONNECTED) {
            return;
        }
        connection.setConnectionStatus(ConnectionStatus.DISCONNECTED);
        connection.setConnectTime(null);

        if(oldConnectionStatus == ConnectionStatus.CONNECTING) {
            connectionStatusChangedHandler.onConnectFailed(connection);
        }
        else {
            connectionStatusChangedHandler.onDisconnect(connection, oldConnectionStatus);
        }

        EventContext<IRCConnection> eventContext = new EventContext<>(connection, null);
        eventBus.publishEvent(ConnectionStatusChangedEvent.builder()
                .context(eventContext)
                .oldStatus(oldConnectionStatus)
                .newStatus(connection.getConnectionStatus())
                .build());

        // TODO: Handle parse ERROR, maybe QUIT
    }

    @Override
    public void disconnect(IRCConnection connection) {
        try {
            if (connection.getSocketChannel() != null) {
                connection.getSocketChannel().close();
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to close socket", e);
        }

        onDisconnect(connection, "");
    }

    @Override
    public void quit(IRCConnection connection, String message) {
        send(connection, "QUIT :" + message);
    }

    @Override
    public void onLineReceived(IRCConnection connection, String line) {
        try {
            long seq = connection.nextInboundLineSeq();
            EventContext<IRCConnection> eventContext = new EventContext<>(connection, seq);
            parser.parse(connection, line, eventContext);

            eventBus.publishEvent(ReceivedLineEvent.builder()
                    .context(eventContext)
                    .raw(line)
                    .build());
        }
        catch (Exception e) {
            LOGGER.error("Failed to parse '{}'", line, e);
        }
    }

    @Override
    public void send(IRCConnection connection, String text) {
        ByteBuffer bb = ByteBuffer.wrap((text+"\r\n").getBytes());

        try {
            SSLProvider ssl = connection.getSsl();
            if (connection.isSSL() || ssl != null) {
                if (ssl == null || !ssl.isHandshakeComplete()) {
                    throw new SSLException("TLS handshake not complete");
                }
                ssl.sendAsync(bb);
            } else {
                connection.socketChannel.write(bb);
            }
            LOGGER.debug("Sent: {}", text.regionMatches(true, 0, "PASS ", 0, 5) ? "PASS <redacted>" : text);
        } catch (IOException | CancelledKeyException e) {
            LOGGER.debug("Failed to send IRC line", e);
        }
    }

    @Override
    public void notice(IRCConnection connection, String target, String format, Object... args) {
        String content;

        if(!ArrayUtils.isEmpty(args)) {
            content = new Formatter().format(format, args).toString();
        }
        else {
            content = format;
        }

        send(connection, "NOTICE %s :%s", target, content);
    }

    @Override
    public void privmsg(IRCConnection connection, String target, String format, Object... args) {
        String content;

        if(!ArrayUtils.isEmpty(args)) {
            content = new Formatter().format(format, args).toString();
        }
        else {
            content = format;
        }

        send(connection, "PRIVMSG %s :%s", target, content);
    }

    @Override
    public IRCServerModel findRandomIRCServer(ConfigurationModel configurationModel) {
        int index = new Random().nextInt(configurationModel.getIrcServers().size());
        return configurationModel.getIrcServers().get(index);
    }

    @Override
    public boolean processSSLInput(IRCConnection connection) {
        SSLProvider ssl = connection.getSsl();
        if (ssl == null) {
            return false;
        }
        try {
            ssl.processReady();
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("TLS connection failed: {}", e.getMessage());
            LOGGER.debug("TLS I/O failed", e);
            disconnect(connection);
        }
        return true;
    }

    @Override
    public void send(IRCConnection connection, String format, Object... args) {
        send(connection, new Formatter().format(format, args).toString());
    }

    @Override
    public ConfigurationModel getConfigurationModel() {
        return null;
    }

    @Override
    public boolean isRegistered(IRCConnection connection) {
        return connection.getConnectionStatus() == ConnectionStatus.REGISTERED;
    }

    @Override
    public void reset(IRCConnection connection) {
    }

    @Override
    public String getIncompleteLine(IRCConnection connection) {
        return null;
    }

    @Override
    public void setIncompleteLine(String incompleteLine) {

    }

    @Override
    public boolean shouldPerformLagCheck(IRCConnection connection) {
        return connection.getConnectionStatus() == ConnectionStatus.REGISTERED
            && !connection.isLagCheckInProgress()
            && connection.getLagCheckNext() != null
            && System.currentTimeMillis() >= connection.getLagCheckNext().getTime();
    }

    @Override
    public void checkLag(IRCConnection ircConnection) {
        Date now = new Date();
        send(ircConnection, "PING :%s", now.getTime());
        ircConnection.setLagCheckInProgress(true);
        ircConnection.setLagCheckSent(now);
        ircConnection.setLagCheckNext(null);
    }

    @Override
    public void handleLagCheckResponse(IRCConnection connection, String data) {
        if (connection.isLagCheckInProgress() && connection.getLagCheckSent().getTime() == Long.valueOf(data)) {
            connection.setLag((int) ((System.currentTimeMillis() - connection.getLagCheckSent().getTime()) / 1000));
            LOGGER.debug("Current lag is {} seconds", connection.getLag());
            connection.setLagCheckInProgress(false);
        }

        connection.setLagCheckNext(new Date(System.currentTimeMillis() + settingService.findInteger(SettingConstants.LAGCHECK_INTERVAL, SettingConstants.LAGCHECK_INTERVAL_DEFAULT) * 1000));
    }

    @Override
    public int getLag(IRCConnection connection) {
        if (connection.isLagCheckInProgress()) {
            connection.setLag((int) ((System.currentTimeMillis() - connection.getLagCheckSent().getTime()) / 1000));
        }

        return connection.getLag();
    }

    @Override
    public void resetLagCheck(IRCConnection connection) {
        connection.setLagCheckInProgress(false);
        connection.setLag(0);
        connection.setLagCheckSent(null);
        connection.setLagCheckNext(null);
    }
}
