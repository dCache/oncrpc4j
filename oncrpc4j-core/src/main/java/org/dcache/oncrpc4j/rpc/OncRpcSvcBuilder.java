/*
 * Copyright (c) 2009 - 2026 Deutsches Elektronen-Synchroton,
 * Member of the Helmholtz Association, (DESY), HAMBURG, GERMANY
 *
 * This library is free software; you can redistribute it and/or modify
 * it under the terms of the GNU Library General Public License as
 * published by the Free Software Foundation; either version 2 of the
 * License, or (at your option) any later version.
 *
 * This library is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Library General Public License for more details.
 *
 * You should have received a copy of the GNU Library General Public
 * License along with this program (see the file COPYING.LIB for more
 * details); if not, write to the Free Software Foundation, Inc.,
 * 675 Mass Ave, Cambridge, MA 02139, USA.
 */
package org.dcache.oncrpc4j.rpc;

import com.google.common.annotations.Beta;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import org.dcache.oncrpc4j.rpc.gss.GssSessionManager;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.glassfish.grizzly.nio.transport.TCPNIOTransport;

import static com.google.common.base.Preconditions.checkArgument;
import static org.dcache.oncrpc4j.grizzly.GrizzlyUtils.getDefaultWorkerPoolSize;
import static org.dcache.oncrpc4j.rpc.net.IpProtocolType.*;


/**
 * A builder of {@link OncRpcSvc} instance having any combination of:
 * <ul>
 *   <li>protocol type</li>
 *   <li>min port number</li>
 *   <li>max port number</li>
 *   <li>autopublish</li>
 * </ul>
 *
 * Usage example:
 * <pre>
 *   OncRpcSvc svc = new OncRpcSvcBuilder()
 *     .withMinPort(2400)
 *     .withMaxPort(2500)
 *     .withTCP()
 *     .withUDP()
 *     .withAutoPublish()
 *     .withRpcService(program1, service1)
 *     .withRpcService(program3, service2)
 *     .withWorkerThreadPoolSize(64)
 *     .build();
 * </pre>
 * @since 2.0
 */
public class OncRpcSvcBuilder {

    private int _protocol = 0;
    private int _minPort = 0;
    private int _maxPort = 0;
    private boolean _autoPublish = true;
    private IoStrategy _ioStrategy = IoStrategy.SAME_THREAD;
    private boolean _withJMX = false;
    private int _backlog = 4096;
    private String _bindAddress = "0.0.0.0";
    private String _serviceName = "OncRpcSvc";
    private GssSessionManager _gssSessionManager;
    private ExecutorService _workerThreadExecutionService;
    private boolean _isClient = false;
    private final Map<OncRpcProgram, RpcDispatchable> _programs = new HashMap<>();
    private int _selectorThreadPoolSize = 0;
    private int _workerThreadPoolSize = 0;
    private boolean _subjectPropagation = false;
    private SSLContext _sslContext = null;
    private Callable<SSLContext> _sslContextProvider = null;
    private boolean _startTLS = false;
    private SSLParameters _sslParams;
    private MemoryAllocator _allocator = MemoryAllocator.DEFAULT;
    private boolean _tcpNoDelay = TCPNIOTransport.DEFAULT_TCP_NO_DELAY;
    private int _maxAsyncWriteQueueSize = 0;
    private OnQueueFull _onQueueFullBehavior = OnQueueFull.FAIL;
    private Duration _sendStallTimeout = Duration.ZERO;

    private Consumer<RpcCall> _callInterceptor = c -> {};

    public OncRpcSvcBuilder withAutoPublish() {
        _autoPublish = true;
        return this;
    }

    @Beta
    public OncRpcSvcBuilder withStartTLS() {
        _startTLS = true;
        return this;
    }

    @Beta
    public OncRpcSvcBuilder withoutStartTLS() {
        _startTLS = false;
        return this;
    }

    public OncRpcSvcBuilder withoutAutoPublish() {
        _autoPublish = false;
        return this;
    }

    public OncRpcSvcBuilder withMaxPort(int maxPort) {
        checkArgument(maxPort >= 0, "Illegal max port value");
        _maxPort = maxPort;
        _minPort = Math.min(_minPort, _maxPort);
        return this;
    }

    public OncRpcSvcBuilder withMinPort(int minPort) {
        checkArgument(minPort >= 0, "Illegal min port value");
        _minPort = minPort;
        _maxPort = Math.max(_minPort, _maxPort);
        return this;
    }

    public OncRpcSvcBuilder withPort(int port) {
        checkArgument(port >= 0, "Illegal port value");
        _minPort = _maxPort = port;
        return this;
    }

    public OncRpcSvcBuilder withTCP() {
        _protocol |= TCP;
        return this;
    }

    public OncRpcSvcBuilder withUDP() {
        _protocol |= UDP;
        return this;
    }

    public OncRpcSvcBuilder withIpProtocolType(int protocolType) {
        _protocol = protocolType;
        return this;
    }

    public OncRpcSvcBuilder withSameThreadIoStrategy() {
        _ioStrategy = IoStrategy.SAME_THREAD;
        return this;
    }

    public OncRpcSvcBuilder withSelectorThreadPoolSize(int threadPoolSize) {
        checkArgument(threadPoolSize > 0, "thread pool size must be positive");
        _selectorThreadPoolSize = threadPoolSize;
        return this;
    }

    public OncRpcSvcBuilder withWorkerThreadIoStrategy() {
        _ioStrategy = IoStrategy.WORKER_THREAD;
        return this;
    }

    public OncRpcSvcBuilder withLeaderFollowerIoStrategy() {
        _ioStrategy = IoStrategy.LEADER_FOLLOWER;
        return this;
    }

    public OncRpcSvcBuilder withWorkerThreadPoolSize(int threadPoolSize) {
        checkArgument(threadPoolSize > 0, "thread pool size must be positive");
        _workerThreadPoolSize = threadPoolSize;
        return this;
    }

    public OncRpcSvcBuilder withIoStrategy(IoStrategy ioStrategy) {
        _ioStrategy = ioStrategy;
        return this;
    }

    public OncRpcSvcBuilder withJMX() {
        _withJMX = true;
        return this;
    }

    public OncRpcSvcBuilder withBacklog(int backlog) {
        _backlog = backlog;
        return this;
    }

    public OncRpcSvcBuilder withBindAddress(String address) {
        _bindAddress = address;
        return this;
    }

    public OncRpcSvcBuilder withServiceName(String serviceName) {
        _serviceName = serviceName;
        return this;
    }

    public OncRpcSvcBuilder withGssSessionManager(GssSessionManager gssSessionManager) {
        _gssSessionManager = gssSessionManager;
        return this;
    }

    public OncRpcSvcBuilder withWorkerThreadExecutionService(ExecutorService executorService) {
        _workerThreadExecutionService = executorService;
        return this;
    }

    public OncRpcSvcBuilder withClientMode() {
        _isClient = true;
        return this;
    }

    public OncRpcSvcBuilder withRpcService(OncRpcProgram program, RpcDispatchable service) {
        _programs.put(program, service);
        return this;
    }

    public OncRpcSvcBuilder withSubjectPropagation() {
        _subjectPropagation = true;
        return this;
    }

    public OncRpcSvcBuilder withoutSubjectPropagation() {
        _subjectPropagation = false;
        return this;
    }

    public OncRpcSvcBuilder withTcpNoDelay(boolean tcpNoDelay) {
        _tcpNoDelay = tcpNoDelay;
        return this;
    }

    /**
     * Set the maximum size of the asynchronous write queue in bytes.
     * When the queue is full, the behavior is determined by {@link #withOnQueueFullBehavior(OnQueueFull)}.
     * A value of 0 (the default) disables the check, preserving the previous unbounded behavior.
     *
     * @param maxAsyncWriteQueueSize maximum queue size in bytes, or 0 to disable
     * @return this builder
     */
    public OncRpcSvcBuilder withMaxAsyncWriteQueueSize(int maxAsyncWriteQueueSize) {
        checkArgument(maxAsyncWriteQueueSize >= 0, "maxAsyncWriteQueueSize must be non-negative");
        _maxAsyncWriteQueueSize = maxAsyncWriteQueueSize;
        return this;
    }

    /**
     * Set the behavior when the asynchronous write queue is full.
     * Only relevant when {@link #withMaxAsyncWriteQueueSize(int)} is set to a positive value.
     *
     * @param behavior the behavior to apply when the queue is full
     * @return this builder
     * @throws IllegalArgumentException if behavior is null
     */
    public OncRpcSvcBuilder withOnQueueFullBehavior(OnQueueFull behavior) {
        checkArgument(behavior != null, "onQueueFullBehavior must not be null");
        _onQueueFullBehavior = behavior;
        return this;
    }

    /**
     * Set the send-stall timeout. If the connection's write queue stays full
     * continuously for this duration, the connection is closed exceptionally.
     * {@link Duration#ZERO} (the default) disables stall detection.
     *
     * @param timeout the stall timeout duration
     * @return this builder
     * @throws IllegalArgumentException if timeout is null or negative
     */
    public OncRpcSvcBuilder withSendStallTimeout(Duration timeout) {
        checkArgument(timeout != null, "sendStallTimeout must not be null");
        checkArgument(!timeout.isNegative(), "sendStallTimeout must not be negative");
        _sendStallTimeout = timeout;
        return this;
    }

    /**
     * Set the send-stall timeout. Convenience method equivalent to
     * {@code withSendStallTimeout(Duration.of(timeout, units.toChronoUnit()))}.
     *
     * @param timeout the stall timeout value
     * @param units the time unit
     * @return this builder
     */
    public OncRpcSvcBuilder withSendStallTimeout(long timeout, TimeUnit units) {
        checkArgument(timeout >= 0, "sendStallTimeout must be non-negative");
        checkArgument(units != null, "sendStallTimeout units must not be null");
        return withSendStallTimeout(Duration.of(timeout, units.toChronoUnit()));
    }

    public OncRpcSvcBuilder withSSLContext(SSLContext sslContext) {
        _sslContext = sslContext;
        return this;
    }

    public OncRpcSvcBuilder withSSLParameters(SSLParameters sslParams) {
        _sslParams = sslParams;
        return this;
    }

    public OncRpcSvcBuilder withMemoryAllocator(MemoryAllocator allocator) {
        _allocator = allocator;
        return this;
    }

    public OncRpcSvcBuilder withSSLContextProvider(Callable<SSLContext> sslContextProvider) {
        _sslContextProvider = sslContextProvider;
        return this;
    }

    public Callable<SSLContext> getSSLContextProvider() {
        return _sslContextProvider;
    }

    public boolean getSubjectPropagation() {
        return _subjectPropagation;
    }

    public int getProtocol() {
        return _protocol;
    }

    public int getMinPort() {
        return _minPort;
    }

    public int getMaxPort() {
        return _maxPort;
    }

    public boolean isAutoPublish() {
        return _autoPublish;
    }

    @Beta
    public boolean isStartTLS() {
        return _startTLS;
    }

    public IoStrategy getIoStrategy() {
        return _ioStrategy;
    }

    public boolean isWithJMX() {
        return _withJMX;
    }

    public int getBacklog() {
        return _backlog;
    }

    public String getBindAddress() {
        return _bindAddress;
    }

    public String getServiceName() {
        return _serviceName;
    }

    public boolean getTcpNoDelay() {
        return _tcpNoDelay;
    }

    /**
     * Returns the transport configuration built from the values set via
     * {@link #withMaxAsyncWriteQueueSize(int)},
     * {@link #withOnQueueFullBehavior(OnQueueFull)} and
     * {@link #withSendStallTimeout(Duration)}.
     *
     * @return the transport configuration
     */
    public BackPressureConfig getBackPressureConfig() {
        return new BackPressureConfig(_maxAsyncWriteQueueSize, _onQueueFullBehavior, _sendStallTimeout);
    }

    public GssSessionManager getGssSessionManager() {
        return _gssSessionManager;
    }

    public OncRpcSvcBuilder withCallInterceptor(Consumer<RpcCall> interceptor) {
        _callInterceptor = interceptor;
        return this;
    }

    public Consumer<RpcCall> getCallInterceptor() {
        return _callInterceptor;
    }

    public ExecutorService getWorkerThreadExecutorService() {
        if (_ioStrategy == IoStrategy.SAME_THREAD ) {
            return MoreExecutors.newDirectExecutorService();
        }

        if (_workerThreadExecutionService != null) {
            return _workerThreadExecutionService;
        }

        ThreadFactory threadFactory = new ThreadFactoryBuilder()
                .setNameFormat(_serviceName + " (%d)")
                .build();

        int threadPoolSize = _workerThreadPoolSize != 0 ? _workerThreadPoolSize
                : getDefaultWorkerPoolSize();

        return Executors.newFixedThreadPool(threadPoolSize, threadFactory);
    }

    public int getSelectorThreadPoolSize() {
        return _selectorThreadPoolSize;
    }

    public int getWorkerThreadPoolSize() {
        return _workerThreadPoolSize;
    }

    public boolean isClient() {
        return _isClient;
    }

    public Map<OncRpcProgram, RpcDispatchable> getRpcServices() {
        return _programs;
    }

    public SSLContext getSSLContext() {
        return _sslContext;
    }

    public SSLParameters getSSLParameters() {
        return _sslParams;
    }

    public MemoryAllocator getMemoryAllocator() {
        return  _allocator;
    }

    public OncRpcSvc build() {

        if (_protocol == 0 || (((_protocol & TCP) != TCP) && ((_protocol & UDP) != UDP))) {
            throw new IllegalArgumentException("invalid protocol: " + _protocol);
        }

        if (_isClient && (_protocol == (TCP | UDP)) ) {
            throw new IllegalArgumentException("Client mode can't be TCP and UDP at the same time");
        }

        if (_isClient && (_maxPort != _minPort)) {
            throw new IllegalArgumentException("Can't use port range in client mode");
        }

        if (_workerThreadExecutionService != null && _workerThreadPoolSize > 0) {
            throw new IllegalArgumentException("Can't set worker thread pool size with external execution service");
        }

        if (_sslContext != null && _sslContextProvider != null) {
            throw new IllegalArgumentException("Can't set both SSLContext and SSLContextProvider");
        }

        return new OncRpcSvc(this);
    }
}
