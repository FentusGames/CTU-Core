package ctu.core.server;

import ctu.core.logger.Log;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;

/**
 * Caps what a connection can make the server write just by being read: the answers
 * TLS gives by itself, and the ping echo. {@link Server} puts it in front of the
 * SslHandler, the only place where TLS's own answers can be seen: they never pass the
 * handlers behind it, so neither the write timeout nor the frame cap knows of them.
 *
 * What the game sends is written from other threads or by tasks of their own, never
 * inside a read, so a client on a slow line that is being sent a lot is not counted.
 */
final class AnswerCap extends ChannelDuplexHandler {

	/** Answers waiting to go out before the connection is closed. A real client has one or two. */
	static final int MAX_WAITING = 1000;

	/** Answers in one {@link #WINDOW_NANOS} before the connection is closed; more than the frame cap lets pings ask for. */
	static final int MAX_IN_WINDOW = 2000;
	static final long WINDOW_NANOS = 10_000_000_000L;

	// Only touched on the channel's event loop.
	private boolean reading;
	private boolean closed;
	private int waiting;
	private int inWindow;
	private long windowStartNanos = System.nanoTime();

	@Override
	public void channelRead(ChannelHandlerContext ctx, Object msg) {
		reading = true;
		try {
			ctx.fireChannelRead(msg);
		} finally {
			reading = false;
		}
	}

	@Override
	public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
		if (!reading || closed) {
			ctx.write(msg, promise);
			return;
		}

		long now = System.nanoTime();
		if (now - windowStartNanos > WINDOW_NANOS) {
			windowStartNanos = now;
			inWindow = 0;
		}
		inWindow++;
		waiting++;
		ctx.write(msg, promise.unvoid().addListener(future -> waiting--));

		if (waiting > MAX_WAITING || inWindow > MAX_IN_WINDOW) {
			closed = true;
			Log.warn("Closing connection from " + ProxyHeaderHandler.clientAddress(ctx.channel()) + ": it asks for more answers than it may (" + waiting + " waiting, " + inWindow + " lately)");
			ctx.close();
		}
	}
}
