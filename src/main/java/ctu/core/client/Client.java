package ctu.core.client;

import java.io.File;
import java.time.Instant;
import java.util.HashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLException;

import ctu.core.abstracts.Packet;
import ctu.core.callbacks.CallbackConnect;
import ctu.core.interfaces.Listener;
import ctu.core.logger.Log;
import ctu.core.packets.PacketPing;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.handler.ssl.util.SimpleTrustManagerFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Base64;
import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.FutureListener;

/**
 * @author     Fentus
 * 
 *             The Client class represents a client that connects to a server via SSL/TLS for secure communication. It initializes an SSL context with the specified SSL provider, protocols, and trust manager during construction. The start() method starts the client with the specified SSL context and ensures that SSL/TLS is being used and that the connection was successful.
 * @param  <T>
 */
public class Client<T> implements Runnable {
	/** Seconds between pings, at most. A client with a short timeout pings sooner, at 0.8 of it: its own
	 *  timeout has to see an answer. One with a longer timeout keeps this pace, so that waiting longer
	 *  on a bad line never means asking less often. */
	private static final int PING_SECONDS_MAX = 8;

	// Creating a thread pool with a cached pool of threads.
	private ScheduledExecutorService executorService = Executors.newScheduledThreadPool(32);

	private final String host;
	private final int port;
	private int timeout;
	private final T connectionObject;
	private final int marshalBufferSize;

	private SslContext sslCtx;

	/**
	 * Process-wide server-certificate pin (base64 SHA-256 of the server's DER
	 * SubjectPublicKeyInfo). When set, every client built afterwards trusts only a
	 * server presenting this public key, instead of a {@code server.crt} trust file
	 * on disk, so a shipped build cannot be repointed at another server by swapping
	 * that file. Null (the default) keeps the old file trust, for dev tools that
	 * talk to a local server with its own certificate. Set once at startup via
	 * {@link #setDefaultCertPin(String)} before the first connection.
	 */
	private static volatile String defaultCertPin = null;

	private long ping = 0;
	private String pingName = "";

	private volatile ClientConnectionHandler<T> connectionHandler;

	/** Listeners registered before the channel existed, attached in initChannel. */
	private final java.util.concurrent.CopyOnWriteArrayList<Listener<T>> pendingListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
	private HashMap<Integer, Class<?>> clazzes = new HashMap<>();

	/** Set on the executor's thread by run(), read by close() on the caller's. */
	private volatile ChannelFuture future;

	private CallbackConnect callbackConnect;

	private ScheduledFuture<?> pingTask;

	/** Set by {@link #useSharedThreads}: the event loop group this client shares with others. Null: it makes its own. */
	private EventLoopGroup sharedGroup;

	protected boolean connected = false;

	/**
	 * Constructs a new Client object with the given host and port. It also initializes the SSL context with the specified SSL provider, protocols, and trust manager for secure communication.
	 *
	 * @param host The hostname to connect to.
	 * @param port The port number to connect to.
	 */
	public Client(String host, int port, int timeout, T connectionObject) {
		this(host, port, timeout, connectionObject, ctu.core.abstracts.Connection.DEFAULT_MARSHAL_BUFFER_SIZE);
	}

	/**
	 * Constructs a new Client with an explicit marshal buffer size for outbound packets.
	 * Must be ≥ the largest expected marshalled packet size on the wire (i.e. ≥ the largest
	 * packet type's colferSizeMax). Bigger buffers cost a few KiB of allocation per packet
	 * sent; smaller is fine for clients that never send big batches.
	 */
	public Client(String host, int port, int timeout, T connectionObject, int marshalBufferSize) {
		this.host = host;
		this.port = port;
		this.timeout = timeout;
		this.connectionObject = connectionObject;
		this.marshalBufferSize = marshalBufferSize;

		try {
			// @formatter:off
			SslContextBuilder builder = SslContextBuilder
					.forClient()
					.sslProvider(SslProvider.JDK)
					.protocols("TLSv1.3");
			// @formatter:on
			// Trust a baked public-key (SPKI) pin when one is set, so the shipped
			// client cannot be repointed at another server by swapping a trust
			// file. With no pin (dev tools against a local server) fall back to the
			// server.crt file beside the process.
			String pin = defaultCertPin;
			if (pin != null && !pin.isEmpty()) {
				builder.trustManager(new SpkiPinTrustManagerFactory(pin));
			} else {
				builder.trustManager(new File("server.crt"));
			}
			this.sslCtx = builder.build();
		} catch (SSLException e) {
			Log.error("SSL context initialization failed", e);
		}
	}

	/**
	 * Sets the process-wide server-certificate pin used by every {@link Client}
	 * built afterwards (see {@link #defaultCertPin}). Call once at startup, before
	 * the first connection; null or empty keeps the {@code server.crt}-file trust.
	 */
	public static void setDefaultCertPin(String spkiSha256Base64) {
		defaultCertPin = spkiSha256Base64;
	}

	/**
	 * Runs this client on threads it shares with other clients instead of its own. A
	 * process with hundreds of clients (the load test) otherwise holds a pool of 32 and
	 * an event loop group per connection, a new pool on every reset, and those thousands
	 * of threads waking together starve every other process on the machine. Call before
	 * {@link #start}. The caller owns both and shuts them down: {@link #close} leaves
	 * them running. A client that never calls this works as it always has.
	 */
	public void useSharedThreads(EventLoopGroup group, ScheduledExecutorService scheduler) {
		// The pool made at construction has no thread until its first task.
		executorService.shutdown();
		this.sharedGroup = group;
		this.executorService = scheduler;
	}

	public void start() {
		start(null);
	}

	/**
	 * Starts the client with the specified SSL context and ensures that SSL/TLS is being used and that the connection was successful.
	 */
	public void start(CallbackConnect callbackConnect) {
		this.callbackConnect = callbackConnect;

		executorService.execute(this);
		int pingSeconds = Math.min(PING_SECONDS_MAX, (int) (timeout * 0.8F));
		// Started again after the server closed the connection: the last start's pings end here.
		if (pingTask != null) {
			pingTask.cancel(false);
		}
		pingTask = executorService.scheduleAtFixedRate(new Runnable() {
			@Override
			public void run() {
				if (connected) {
					getClient().sendTCP(new PacketPing().withTime(Instant.now()));
					if (pingName != null && !pingName.isEmpty()) {
						Log.trace(String.format("[%s] Ping sent (M/S): %.2f", pingName, ping / 1_000_000.0F));
					}
				}
			}
		}, pingSeconds, pingSeconds, TimeUnit.SECONDS);
	}

	public void reset() {
		callbackConnect = null;

		close();

		// Creating a thread pool with a cached pool of threads. A shared one stays as it is.
		if (sharedGroup == null) {
			executorService = Executors.newScheduledThreadPool(32);
		}

		// close() has closed the channel, or on its event loop started to: a sync()
		// here would throw BlockingOperationException there while it is still open.

		connected = false;
		future = null;
		connectionHandler = null;
	}

	public void sendTCP(Packet packet) {
		if (connectionHandler != null && isConnected()) {
			connectionHandler.sendTCP(packet);
		} else {
			Log.debug("Cannot send TCP: not connected.");
		}
	}

	/** Gives the class its packet id; throws when there is none left ({@link ctu.core.abstracts.Connection#register}). */
	public void register(Class<?> clazz) {
		ctu.core.abstracts.Connection.register(clazzes, clazz);
	}

	public HashMap<Integer, Class<?>> getRegisteredPackets() {
		return clazzes;
	}

	public void setRegisteredPackets(HashMap<Integer, Class<?>> packets) {
		this.clazzes = new HashMap<>(packets);
	}

	@Override
	public void run() {
		// Create a new event loop group, unless this client shares one that outlives it.
		EventLoopGroup shared = sharedGroup;
		EventLoopGroup group = shared != null ? shared : new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());

		try {
			// Create a new Bootstrap instance.
			Bootstrap bootstrap = new Bootstrap();

			// Set the event loop group, channel, and handler.
			bootstrap.group(group).channel(NioSocketChannel.class).handler(new ChannelInitializer<SocketChannel>() {
				@Override
				public void initChannel(SocketChannel ch) throws Exception {
					// Get the pipeline for the channel.
					ChannelPipeline pipeline = ch.pipeline();

					// Add the SSL handler to the pipeline.
					// Disable hostname verification since we pin the server certificate directly.
					SslHandler sslHandler = sslCtx.newHandler(ch.alloc(), host, port);
					SSLEngine engine = sslHandler.engine();
					SSLParameters params = engine.getSSLParameters();
					params.setEndpointIdentificationAlgorithm("");
					engine.setSSLParameters(params);
					pipeline.addLast(sslHandler);

					// Log TLS handshake result with a clear message
					sslHandler.handshakeFuture().addListener(future -> {
						if (future.isSuccess()) {
							Log.debug("TLS OK: " + host + ":" + port);
						} else {
							Throwable cause = future.cause();
							String reason = describeTlsFailure(cause);
							if (isExpectedConnectionFailure(cause)) {
								Log.debug("TLS: " + host + ":" + port + " - " + reason);
							} else {
								Log.error("TLS: " + host + ":" + port + " - " + reason);
							}
						}
					});

					// Re-frame the inbound stream on the 2-byte big-endian length prefix written
					// by Connection.sendTCP, mirroring the decoder the server side already
					// installs. Without this the client treats every socket read as exactly one
					// application packet, which TCP never guarantees: a large server->client
					// payload always fragments (TLS records cap at 16 KiB) and back-to-back
					// small packets can coalesce into a single read. Both silently corrupt the
					// packet stream. lengthAdjustment=1 accounts for the 1-byte type field
					// between the length prefix and the counted payload; the 65535+3 cap
					// matches the wire's own 16-bit length field.
					pipeline.addLast(new io.netty.handler.codec.LengthFieldBasedFrameDecoder(65535 + 3, 0, 2, 1, 0));

					// Add a basic timeout if the client has not sent or received information in
					// past X seconds.
					ch.pipeline().addLast(new ReadTimeoutHandler(timeout)).addLast(new WriteTimeoutHandler(timeout));

					// Assign new instance
					connectionHandler = new ClientConnectionHandler<>(Client.this, connectionObject);
					connectionHandler.setMarshalBufferSize(marshalBufferSize);

					// Set the classes for the connection handler.
					connectionHandler.setClazzes(clazzes);

					// Attach any listeners registered before the connection existed, so that
					// addListener() can be called at configuration time - which is the order
					// the documented usage uses - without missing channelActive.
					for (Listener<T> pending : pendingListeners) {
						connectionHandler.addListener(pending);
					}

					// Add the connection handler to the pipeline.
					pipeline.addLast(connectionHandler);

					// Add a channel inbound handler adapter to the pipeline.
					pipeline.addLast(new ChannelInboundHandlerAdapter() {
						@Override
						public void channelActive(ChannelHandlerContext ctx) throws Exception {
							// Check if both the client and server have SSL/TLS enabled.
							if (ctx.pipeline().get(SslHandler.class) != null) {
								Log.debug("Both client and server have SSL/TLS enabled");
							} else {
								Log.debug("Either client or server does not have SSL/TLS enabled, disconnecting both.");
								// Close the channel if SSL/TLS is not enabled.
								ctx.close();
							}
						}
					});

					pipeline.addLast(new ChannelInboundHandlerAdapter() {
						@Override
						public void channelInactive(ChannelHandlerContext ctx) throws Exception {
							connected = false;
							super.channelInactive(ctx);
						}
					});
				}
			});

			// Connect to the host and port.
			future = bootstrap.connect(host, port);

			// Add a future listener to check if the connection was successful.
			future.addListener(new FutureListener<Void>() {
				@Override
				public void operationComplete(Future<Void> future) throws Exception {
					connected = future.isSuccess();

					if (connected) {
						Log.trace("Connection success");
					} else {
						Log.trace("Connection failed");
					}

					if (callbackConnect != null) {
						callbackConnect.execute(connected);
					}
				}
			});

			// An own group waits here for the close and then goes with it. On shared threads
			// this returns at once: waiting would hold a shared thread for the connection's life.
			if (shared == null) {
				try {
					future.channel().closeFuture().sync();
				} catch (InterruptedException e) {
				}
			}
		} finally {
			if (shared == null) {
				group.shutdownGracefully();
			}
		}
	}

	public Client<T> getClient() {
		return this;
	}

	/**
	 * Registers a listener. Safe to call before or after {@link #start}: the
	 * connection handler only exists once the channel is initialised, so listeners
	 * added earlier are held here and attached when it is. They are also retained so
	 * that a reconnect re-attaches them.
	 */
	public void addListener(Listener<T> listener) {
		if (!pendingListeners.contains(listener)) {
			pendingListeners.add(listener);
		}
		ClientConnectionHandler<T> handler = connectionHandler;
		if (handler != null) {
			handler.addListener(listener);
		}
	}

	public void removeListener(Listener<T> listener) {
		pendingListeners.remove(listener);
		ClientConnectionHandler<T> handler = connectionHandler;
		if (handler != null) {
			handler.removeListener(listener);
		}
	}

	public void setPing(long ping) {
		this.ping = ping;
	}

	public void setPingName(String pingName) {
		this.pingName = pingName;
	}

	/**
	 * Closes the channel, then stops the ping task and the executor. The channel goes
	 * first because run() is parked on its closeFuture: closing it is what lets that
	 * task end, so the executor then terminates at once. The other way round,
	 * awaitTermination ran out its full 3 s on every live client before the channel
	 * was closed, and every login waited on the lobby's close (2026-10-21).
	 * <p>
	 * On the channel's own event loop (a packet handler resetting the client it came
	 * in on) the close is only started: waiting for it there, or for the task that
	 * waits for it, would wait on the thread that has to do it. A client whose event
	 * loop is already gone still throws RejectedExecutionException, after its ping
	 * task and executor are stopped. On shared threads ({@link #useSharedThreads}) only
	 * the channel and the ping task stop.
	 */
	public void close() {
		connected = false;

		boolean onEventLoop = false;
		try {
			ChannelFuture f = future;
			if (f != null) {
				Channel channel = f.channel();
				onEventLoop = channel.eventLoop().inEventLoop();
				if (onEventLoop) {
					channel.close();
				} else {
					try {
						channel.close().sync();
					} catch (InterruptedException e) {
						Log.error("Channel close interrupted", e);
					}
				}
			}
		} finally {
			if (pingTask != null) {
				pingTask.cancel(false);
				pingTask = null;
			}

			// Shared threads belong to the caller of useSharedThreads, and run on.
			if (sharedGroup == null) {
				executorService.shutdown(); // initiate shutdown
			}

			// On the event loop run() can only end once this thread is free to finish the close.
			if (!onEventLoop && sharedGroup == null) {
				try {
					// run() returns as soon as the closed channel wakes it
					if (!executorService.awaitTermination(3, TimeUnit.SECONDS)) {
						executorService.shutdownNow(); // force shutdown if tasks are still running after 3 seconds
					}
				} catch (InterruptedException ex) {
					executorService.shutdownNow(); // force shutdown if waiting is interrupted
				}
			}
		}
	}

	public ScheduledExecutorService getExecutorService() {
		return executorService;
	}

	public boolean isConnected() {
		return connected && future != null && future.channel().isActive();
	}

	private static boolean isExpectedConnectionFailure(Throwable cause) {
		if (cause == null) return false;
		String msg = cause.getMessage();
		if (msg != null && (msg.contains("SslHandler removed") || msg.contains("Connection refused"))) return true;
		if (cause instanceof java.nio.channels.ClosedChannelException) return true;
		return false;
	}

	private static String describeTlsFailure(Throwable cause) {
		if (cause == null) {
			return "Unknown error";
		}

		String msg = cause.getMessage();

		if (msg != null && msg.contains("SslHandler removed before handshake completed")) {
			return "Connection closed before TLS handshake completed (server may not be ready yet)";
		}

		if (cause instanceof java.security.cert.CertificateException || (msg != null && msg.contains("certificate"))) {
			return "Certificate error - server.crt may be invalid, expired, or mismatched";
		}

		if (cause instanceof java.net.ConnectException || (msg != null && msg.contains("Connection refused"))) {
			return "Connection refused - server is not running or port is wrong";
		}

		if (cause instanceof javax.net.ssl.SSLHandshakeException) {
			return "TLS handshake rejected - " + msg;
		}

		if (cause instanceof java.nio.channels.ClosedChannelException) {
			return "Connection closed unexpectedly during TLS handshake";
		}

		return cause.getClass().getSimpleName() + ": " + msg;
	}

	/**
	 * A Netty trust-manager factory that accepts a server only when the SHA-256 of
	 * its leaf certificate's SubjectPublicKeyInfo (DER) matches a baked base64 pin.
	 * The chain is otherwise not validated against any CA (the server certificate
	 * is self-signed and pinned by key), but certificate validity dates are still
	 * checked. Pinning the public key survives a certificate re-issue that keeps
	 * the same key.
	 */
	private static final class SpkiPinTrustManagerFactory extends SimpleTrustManagerFactory {
		private final X509TrustManager trustManager;

		SpkiPinTrustManagerFactory(String pinBase64) {
			this.trustManager = new X509TrustManager() {
				@Override
				public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
					throw new CertificateException("client certificates are not accepted");
				}

				@Override
				public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
					if (chain == null || chain.length == 0) {
						throw new CertificateException("no server certificate presented");
					}
					X509Certificate leaf = chain[0];
					leaf.checkValidity();
					String presented;
					try {
						MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
						presented = Base64.getEncoder().encodeToString(sha256.digest(leaf.getPublicKey().getEncoded()));
					} catch (Exception e) {
						throw new CertificateException("could not compute the server public-key pin", e);
					}
					if (!pinBase64.equals(presented)) {
						throw new CertificateException("server public-key pin mismatch");
					}
				}

				@Override
				public X509Certificate[] getAcceptedIssuers() {
					return new X509Certificate[0];
				}
			};
		}

		@Override
		protected void engineInit(KeyStore keyStore) {
		}

		@Override
		protected void engineInit(ManagerFactoryParameters managerFactoryParameters) {
		}

		@Override
		protected TrustManager[] engineGetTrustManagers() {
			return new TrustManager[] { trustManager };
		}
	}
}
