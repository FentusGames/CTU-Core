package ctu.core.server;

import java.util.function.BooleanSupplier;

import ctu.core.logger.Log;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;

/**
 * Caps what a connection can make the server write just by being read: the answers
 * TLS gives by itself, and the ping echo. {@link Server} puts it in front of the
 * SslHandler, the only place where TLS's own answers can be seen: they never pass the
 * handlers behind it, so neither the write timeout nor the frame cap knows of them.
 *
 * What the game sends is written from other threads or by tasks of their own, never
 * inside a read, so a client on a slow line that is being sent a lot is not counted.
 *
 * It also counts the TLS records that come in. Some carry nothing for the application and
 * are not answered either, so no handler behind the SslHandler would ever count them. And one
 * record can hold thousands of TLS's own messages, so what the records carry that never comes
 * out as application data ({@link #plaintext}) is counted too, in bytes.
 */
final class AnswerCap extends ChannelDuplexHandler {

	/** Answers waiting to go out before the connection is closed. A real client has one or two. */
	static final int MAX_WAITING = 1000;

	/** Answers in one {@link #WINDOW_NANOS} before the connection is closed; more than the frame cap lets pings ask for. */
	static final int MAX_IN_WINDOW = 2000;
	static final long WINDOW_NANOS = 10_000_000_000L;

	/**
	 * TLS records read in one {@link #WINDOW_NANOS} before the connection is closed. A frame is
	 * one record at most (several share one, and only a frame over 16 KB takes a second), and
	 * the frame cap closes a connection before it has sent 3,000 frames in that time.
	 */
	static final int MAX_RECORDS_IN_WINDOW = 4000;

	/**
	 * Bytes in one {@link #WINDOW_NANOS} that came in records and were no application data. A
	 * handshake takes about 2 KB of them, and after it a client sends next to none.
	 */
	static final int MAX_SILENT_IN_WINDOW = 8 * 1024;

	/** A TLS record's header: its type, two bytes of version, two of length. */
	private static final int RECORD_HEADER = 5;

	/** What TLS 1.3 adds inside a record: a byte for the type of its content and the 16 of its tag. */
	private static final int RECORD_OVERHEAD = 17;

	/** Zero bytes that Java's own TLS adds to every record of application data. */
	private static final int RECORD_PADDING = 16;

	/** Whether this connection may send any number of records, such as another server's link. */
	private final BooleanSupplier exempt;

	// Only touched on the channel's event loop.
	private boolean reading;
	private boolean closed;
	private int waiting;
	private int inWindow;
	private long windowStartNanos = System.nanoTime();
	private int records;
	private long recordsSinceNanos = System.nanoTime();
	/** Header bytes seen of the record being read, the first byte of its length, and what is left of its body. */
	private int headerRead;
	private int lengthHigh;
	private int bodyLeft;
	/** What the record being read adds to {@link #silent} once it is whole. */
	private int silentWhenEnded;
	/** Bytes of the finished records of this window less the application data that came out of them. */
	private long silent;

	AnswerCap(BooleanSupplier exempt) {
		this.exempt = exempt;
	}

	@Override
	public void channelRead(ChannelHandlerContext ctx, Object msg) {
		if (closed || (msg instanceof ByteBuf bytes && !admitRecords(ctx, bytes))) {
			ReferenceCountUtil.release(msg);
			return;
		}
		reading = true;
		try {
			ctx.fireChannelRead(msg);
		} finally {
			reading = false;
		}
		// The SslHandler has passed on all there was in the records that ended in this read.
		if (silent > MAX_SILENT_IN_WINDOW && !closed) {
			if (exempt.getAsBoolean()) {
				silent = 0;
				return;
			}
			closed = true;
			Log.warn("Closing connection from " + ProxyHeaderHandler.clientAddress(ctx.channel()) + ": its TLS records carry too little application data (" + silent + " bytes of something else lately)");
			ctx.close();
		}
		silent = Math.max(0, silent);
	}

	/** Goes right behind the SslHandler: tells this one how much application data comes out of it. */
	ChannelInboundHandlerAdapter plaintext() {
		return new ChannelInboundHandlerAdapter() {
			@Override
			public void channelRead(ChannelHandlerContext ctx, Object msg) {
				if (msg instanceof ByteBuf bytes) {
					// Once a record.
					silent -= bytes.readableBytes() + RECORD_PADDING;
				}
				ctx.fireChannelRead(msg);
			}
		};
	}

	/** Counts the records that begin in {@code bytes}. False, and the connection closed, when they are too many. */
	private boolean admitRecords(ChannelHandlerContext ctx, ByteBuf bytes) {
		long now = System.nanoTime();
		if (now - recordsSinceNanos > WINDOW_NANOS) {
			recordsSinceNanos = now;
			records = 0;
			silent = 0;
		}
		records += countRecords(bytes);
		if (records <= MAX_RECORDS_IN_WINDOW) {
			return true;
		}
		if (exempt.getAsBoolean()) {
			records = 0;
			return true;
		}
		closed = true;
		Log.warn("Closing connection from " + ProxyHeaderHandler.clientAddress(ctx.channel()) + ": it sends more TLS records than it may (" + records + " lately)");
		ctx.close();
		return false;
	}

	/** How many records have their header end in {@code bytes}, which a read may cut anywhere. Leaves the bytes unread, and adds those of each record that ends to {@link #silent}. */
	int countRecords(ByteBuf bytes) {
		int begun = 0;
		int at = bytes.readerIndex();
		int end = bytes.writerIndex();
		while (at < end) {
			if (bodyLeft > 0) {
				int skip = Math.min(bodyLeft, end - at);
				bodyLeft -= skip;
				at += skip;
				if (bodyLeft == 0) {
					silent += silentWhenEnded;
				}
				continue;
			}
			int b = bytes.getUnsignedByte(at++);
			headerRead++;
			if (headerRead == RECORD_HEADER - 1) {
				lengthHigh = b;
			} else if (headerRead == RECORD_HEADER) {
				bodyLeft = lengthHigh << 8 | b;
				silentWhenEnded = Math.max(0, bodyLeft - RECORD_OVERHEAD);
				headerRead = 0;
				begun++;
			}
		}
		return begun;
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
