package ctu.core.abstracts;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.nio.BufferUnderflowException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.InputMismatchException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import ctu.core.interfaces.Compression;
import ctu.core.logger.Log;
import ctu.core.server.ProxyHeaderHandler;
import ctu.core.server.Server;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;

/**
 * @author     Fentus
 * 
 *             The Connection class is an abstract class that provides methods to handle connection data such as compression, decompression, sending TCP and UDP packets, and converting bytes to packets. The class also contains a list of acceptable classes that it can check against.
 * @param  <T>
 */
public class Connection<T> extends SimpleChannelInboundHandler<ByteBuf> {
	private long connectionID = -1;
	private long userID = -1;
	private final T connectionObject;
	private boolean inactive = false;

	// The acceptable classes that the Connection class can check against when handling packets.
	private PacketTable table = PacketTable.EMPTY;

	// Bandwidth tracking per packet type: packetName -> [count, totalBytes]
	private final ConcurrentHashMap<String, long[]> packetBytesSent = new ConcurrentHashMap<>();
	private final AtomicLong totalBytesSent = new AtomicLong();
	private final AtomicLong totalBytesReceived = new AtomicLong();

	// This field is an instance of the ChannelHandlerContext class that represents the context of the Netty channel.
	// It is used to send packets to the remote address.
	private ChannelHandlerContext ctx;

	/**
	 * Constructs a new Connection with the given non-null connection object.
	 * 
	 * @param connectionObject the connection object associated with this connection
	 */
	public Connection(T connectionObject) {
		this.connectionObject = Objects.requireNonNull(connectionObject, "connectionObject must not be null");
	}

	@Override
	public void channelActive(ChannelHandlerContext ctx) throws Exception {
		this.ctx = ctx;
	}

	@Override
	protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) throws Exception {

	}

	/**
	 * This method takes an array of bytes and converts it into a Packet object. It returns null if the bytes array is null or has a length of 0. Otherwise, it extracts the index and the associated class from the list of acceptable classes based on the index. Then, it instantiates the class and uses its unmarshal() method to deserialize the packet data. The deserialization is performed by first decompressing the byte array and then calling the unmarshal() method.
	 * 
	 * @param  bytes
	 * @return
	 */
	public Packet bytesToPacket(byte[] bytes) {
		if (bytes == null || bytes.length < 3) {
			return null;
		}

		if ((bytes[2] & 0xFF) == STREAM_FRAME_ID) {
			return acceptsStreamFrames() ? streamFrameToPacket(bytes) : null;
		}

		final int id = readId(bytes, 2);

		final Class<?> clazz = table.classOf(id);

		if (clazz == null) {
			Log.debug("Packet with an unknown id: " + id);
			unreadable();
			return null;
		}

		if (!decodes(clazz)) {
			Log.trace("Packet not decoded: " + clazz.getSimpleName());
			return null;
		}

		try {
			Packet packet = (Packet) clazz.getConstructor().newInstance();
			byte[] plain = compression.decompress(Arrays.copyOfRange(bytes, 2 + idBytes(id), bytes.length));
			packet.unmarshal(plain, 0);
			decoded(plain.length);
			return packet;
		} catch (final InstantiationException | IllegalAccessException | InvocationTargetException | NoSuchMethodException | SecurityException | BufferUnderflowException e) {
			// One line and no stack trace: anyone can send bytes that do not read.
			Log.debug("Unreadable " + clazz.getSimpleName() + ": " + e);
		} catch (final InputMismatchException | IOException | ArrayIndexOutOfBoundsException | NegativeArraySizeException e) {
			Log.debug("Packet parse error: " + e.getMessage());
		}

		// Unreadable: nobody gets it, not even as an empty packet of its type.
		unreadable();
		return null;
	}

	/** Told how many bytes the packet just read had once inflated. */
	protected void decoded(int plainBytes) {
	}

	/** Told of every frame that could not be read. A server closes a connection that keeps sending them. */
	protected void unreadable() {
	}

	/** A frame from {@link #sendTCPStreamed}: inflated in the stream's order, its packet's id first inside. */
	private Packet streamFrameToPacket(byte[] bytes) {
		if (streamInflater == null) {
			streamInflater = new Inflater(true);
		}
		try {
			byte[] input = Arrays.copyOfRange(bytes, 3, bytes.length + SYNC_TAIL.length);
			System.arraycopy(SYNC_TAIL, 0, input, bytes.length - 3, SYNC_TAIL.length);
			streamInflater.setInput(input);
			ByteArrayOutputStream plain = new ByteArrayOutputStream(bytes.length * 3 + 64);
			byte[] tmp = CHUNK.get();
			int size;
			while ((size = streamInflater.inflate(tmp)) > 0) {
				plain.write(tmp, 0, size);
				if (plain.size() > MAX_DECOMPRESSED_SIZE) {
					throw new IOException("Streamed packet exceeds " + MAX_DECOMPRESSED_SIZE + " bytes - refusing.");
				}
			}
			byte[] out = plain.toByteArray();
			int id = readId(out, 0);
			Class<?> clazz = table.classOf(id);
			if (clazz == null) {
				Log.debug("Streamed packet with an unknown id: " + id);
				return null;
			}
			Packet packet = (Packet) clazz.getConstructor().newInstance();
			packet.unmarshal(out, idBytes(id));
			return packet;
		} catch (final InstantiationException | IllegalAccessException | InvocationTargetException | NoSuchMethodException | SecurityException | BufferUnderflowException e) {
			Log.error("Streamed packet instantiation/unmarshal error", e);
		} catch (final DataFormatException | IOException e) {
			// No frame after this one can be read, and pings still go, so no timeout would
			// ever notice. Closing is what a client knows how to come back from.
			Log.error("Packet stream broken: closing the connection", e);
			if (ctx != null) ctx.close();
		} catch (final InputMismatchException | ArrayIndexOutOfBoundsException | NegativeArraySizeException e) {
			Log.error("Streamed packet parse error", e);
		}
		return null;
	}

	/**
	 * Whether a packet of this type is worth decoding at all, asked with only its id read.
	 * Decoding is where a hostile packet costs most, so what this end would drop anyway
	 * is dropped here (a server asks its type gate, {@code Server.setTypeGate}).
	 */
	protected boolean decodes(Class<?> type) {
		return true;
	}

	/** The most a packet may inflate to on this end; see {@link #MAX_DECOMPRESSED_SIZE}. */
	protected int maxDecompressed() {
		return MAX_DECOMPRESSED_SIZE;
	}

	/** Whether this end reads {@link #STREAM_FRAME_ID} frames: only a client does, as only a server sends them. */
	protected boolean acceptsStreamFrames() {
		return false;
	}

	/**
	 * This field is an instance of the Compression interface that provides methods for compressing and decompressing data. It is used to compress and decompress packet data before and after transmission.
	 */
	private Compression compression = new Compression() {
		@Override
		public byte[] compress(byte[] bytes) throws IOException {
			// The thread's own deflater, reset rather than made: a new one per packet
			// set up and tore down zlib's native state (some 256 KB) every time, and
			// with a big fight in view a tick sends hundreds of batches - most of the
			// sending thread's time (thread dumps, 2026-10-20). A reset deflater
			// writes the same stream a new one would.
			Deflater dfl = DEFLATER.get();
			dfl.reset();
			try {
				dfl.setInput(bytes);
				dfl.finish();

				ByteArrayOutputStream baos = new ByteArrayOutputStream(bytes.length / 2 + 64);
				byte[] tmp = CHUNK.get();

				while (!dfl.finished()) {
					int size = dfl.deflate(tmp);
					baos.write(tmp, 0, size);
				}

				return baos.toByteArray();
			} finally {
				// Let go of the input now, not at the thread's next packet.
				dfl.reset();
			}
		}

		@Override
		public byte[] decompress(byte[] bytes) throws IOException {
			// The thread's own inflater, as compress() keeps its deflater.
			Inflater iflr = INFLATER.get();
			iflr.reset();
			try {
				iflr.setInput(bytes);

				ByteArrayOutputStream baos = new ByteArrayOutputStream(bytes.length * 3 + 64);
				byte[] tmp = CHUNK.get();
				int total = 0;

				while (!iflr.finished()) {
					int size = iflr.inflate(tmp);
					if (size == 0 && !iflr.finished()) {
						if (iflr.needsInput()) {
							// No more compressed input to consume and stream never
							// signalled finished() - malformed/truncated data.
							break;
						}
						// It asks for a preset dictionary, which compress() never uses.
						throw new IOException("Compressed packet needs a preset dictionary - refusing.");
					}
					total += size;
					if (total > maxDecompressed()) {
						throw new IOException("Decompressed packet exceeds " + maxDecompressed()
								+ " bytes - refusing (possible decompression bomb).");
					}
					baos.write(tmp, 0, size);
				}

				return baos.toByteArray();
			} catch (IOException ex) {
				throw ex;
			} catch (Exception ex) {
				throw new IOException("Decompression error", ex);
			} finally {
				iflr.reset();
			}
		}
	};

	/**
	 * Each thread's zlib streams and scratch, reused packet after packet (see
	 * compress()). Per thread, not per connection: a server sends to one
	 * connection from its tick workers and its event loop at once. Never ended:
	 * one per sending thread for the life of the thread, and the JDK frees its
	 * native memory when the thread is gone.
	 */
	private static final ThreadLocal<Deflater> DEFLATER = ThreadLocal.withInitial(() -> new Deflater(Deflater.BEST_SPEED));
	private static final ThreadLocal<Inflater> INFLATER = ThreadLocal.withInitial(Inflater::new);
	private static final ThreadLocal<byte[]> CHUNK = ThreadLocal.withInitial(() -> new byte[4 * 1024]);
	/** The thread's marshal buffer, grown to the largest {@link #marshalBufferSize} it has been asked for. */
	private static final ThreadLocal<byte[]> MARSHAL = new ThreadLocal<>();

	/**
	 * Hard ceiling on decompressed packet size, enforced during inflate before any
	 * bytes reach Colfer's unmarshal. The largest legitimate marshalled packet
	 * project-wide is capped at colferSizeMax = 4098 bytes (see
	 * PacketClientUpdateBatch), so this leaves generous headroom while still
	 * refusing a tiny malicious payload that would otherwise inflate to gigabytes.
	 */
	private static final int MAX_DECOMPRESSED_SIZE = 64 * 1024;

	/**
	 * packetToBytes takes a Compression object as an argument and returns a compressed version of the marshalled packet data. The method compresses the packet data using the compress method of the Compression object, and then checks whether the compressed data exceeds the MTU size limit of 1500 bytes. If the compressed data is larger than the MTU size, the method prints a warning message to the console.
	 *
	 * Note that the default buffer size for the byte array used in the getData method is 4096 bytes. Subclasses may override this value if necessary.
	 * 
	 * @param  compression
	 * @return
	 */
	/** Default marshal buffer size used when callers don't explicitly configure one. */
	public static final int DEFAULT_MARSHAL_BUFFER_SIZE = 4096;

	private int marshalBufferSize = DEFAULT_MARSHAL_BUFFER_SIZE;

	/**
	 * Configure the per-packet marshal buffer size. Must be ≥ the largest expected
	 * marshalled packet size (i.e. ≥ the largest packet type's colferSizeMax). The default
	 * (4 KiB) suits small packets; raise it on Client/Server when batching large bundled
	 * packets like PacketPositionBatch with raised colferSizeMax.
	 */
	public void setMarshalBufferSize(int size) {
		if (size > 0) this.marshalBufferSize = size;
	}

	public int getMarshalBufferSize() {
		return marshalBufferSize;
	}

	public byte[] packetToBytes(Compression compression, Packet packet) {
		// Sized via {@link #setMarshalBufferSize}; configured per-Client/Server at construction time.
		// The thread's own, as the deflater is: only the marshalled bytes are copied out of it.
		byte[] buf = MARSHAL.get();
		if (buf == null || buf.length < marshalBufferSize) {
			buf = new byte[marshalBufferSize];
			MARSHAL.set(buf);
		}
		byte[] out = null;

		try {
			out = compression.compress(Arrays.copyOf(buf, packet.marshal(buf, 0)));
		} catch (IOException e) {
			Log.error("Packet compression error", e);
		}

		if (out == null) {
			return null;
		}

		if (out.length > 1500) {
			Log.warn("[WARN][PACKET_OVERSIZE] " + packet.getClass().getSimpleName()
					+ " is " + out.length + " bytes compressed, exceeds MTU 1500 - will fragment.");
		}

		return out;
	}

	/**
	 * This method sends a TCP packet containing the given Packet object. It creates a byte array that contains a header and the packet data, where the header is the same as in the sendUDP() method. The method then sends the data using the Netty channel.
	 * 
	 * @param  packet
	 * @return
	 */
	public void sendTCP(Packet packet) {
		send(packet, false);
	}

	/**
	 * Unflushed bytes a deferred packet may join: one TLS record's plaintext (SslHandler
	 * wraps up to 16 KB a record), so each flush of deferred packets goes as one full record.
	 */
	public static final int DEFERRED_FLUSH_BYTES = 16 * 1024;

	/** Bytes {@link #sendTCPDeferred} wrote since its last flush. */
	private final AtomicInteger deferredBytes = new AtomicInteger();

	/**
	 * Sends the packet as {@link #sendTCP} does, the same bytes in the same order, but
	 * leaves it unflushed until {@link #flushTCP}, any sendTCP on this connection, or a
	 * deferred packet that would take the unflushed bytes past {@link #DEFERRED_FLUSH_BYTES}.
	 * For a burst to one connection, such as a tick's position batches: every flush is a
	 * TLS record, a socket write and an event-loop wakeup, and a 5,000-NPC fight flushed
	 * ~326 packets a tick to each pilot (2026-10-20, FlushProbe: 21 flushes instead, the
	 * server's event loop went from 8.7 to 0.9 ms a tick a pilot, and the client got the
	 * tick's last packet ~3 ms sooner). Whoever defers calls {@link #flushTCP} when the
	 * burst ends, in a finally.
	 */
	public void sendTCPDeferred(Packet packet) {
		send(packet, true);
	}

	/** Flushes what {@link #sendTCPDeferred} left unflushed; does nothing when that is nothing. */
	public void flushTCP() {
		if (deferredBytes.getAndSet(0) > 0 && ctx != null) {
			ctx.flush();
		}
	}

	/**
	 * The frame id of a packet in this connection's one deflate stream, never a packet's
	 * own. Inside it, once inflated, the packet's own id comes first.
	 */
	public static final int STREAM_FRAME_ID = 255;

	/**
	 * What opens a two-byte id, never a packet's own: the next byte is the packet's id
	 * less {@link #FIRST_WIDE_ID}. Ids below this one go as one byte, as they always did.
	 */
	public static final int WIDE_ID = 254;

	/** The first id that goes as two bytes. 254 and 255 are the frame's, never a packet's. */
	public static final int FIRST_WIDE_ID = 256;

	/** The packet types one connection can carry: ids 0 to 253, then 256 to 511. */
	public static final int MAX_PACKETS = WIDE_ID + 256;

	/**
	 * Gives {@code clazz} the next free id in {@code clazzes}. Both ends register the same
	 * classes in the same order, which is all that makes their ids agree. The 255th class
	 * and later cost a byte more on every send, so the busy ones belong among the first 254.
	 *
	 * @throws IllegalStateException when all {@link #MAX_PACKETS} ids are taken
	 */
	public static void register(HashMap<Integer, Class<?>> clazzes, Class<?> clazz) {
		int place = clazzes.size();
		if (place >= MAX_PACKETS) {
			throw new IllegalStateException("No packet id left for " + clazz.getName() + ": all " + MAX_PACKETS
					+ " are taken. Register fewer classes (one that only rides inside another packet needs no id).");
		}
		clazzes.put(place < WIDE_ID ? place : place - WIDE_ID + FIRST_WIDE_ID, clazz);
	}

	/** How many bytes {@code id} takes on the wire. */
	private static int idBytes(int id) {
		return id < FIRST_WIDE_ID ? 1 : 2;
	}

	/** Writes {@code id} into {@code buf} from {@code at} on; {@link #idBytes} long. */
	private static void writeId(int id, byte[] buf, int at) {
		if (id >= FIRST_WIDE_ID) {
			buf[at++] = (byte) WIDE_ID;
		}
		buf[at] = (byte) id;
	}

	/** The id in {@code buf} from {@code at} on, or -1 when it is cut short. */
	private static int readId(byte[] buf, int at) {
		if (at >= buf.length) {
			return -1;
		}
		int first = buf[at] & 0xFF;
		if (first != WIDE_ID) {
			return first;
		}
		return at + 1 < buf.length ? FIRST_WIDE_ID + (buf[at + 1] & 0xFF) : -1;
	}

	/** What every SYNC_FLUSH ends with: left off the wire, and given back to the inflater. */
	private static final byte[] SYNC_TAIL = { 0, 0, (byte) 0xFF, (byte) 0xFF };

	private final Object streamLock = new Object();
	/** The sending end's stream; about 256 KB of native memory, made at its first packet, ended as the connection goes inactive. */
	private Deflater streamDeflater;
	/** The reading end's; only the connection's own read thread touches it. */
	private Inflater streamInflater;

	/**
	 * Sends the packet as {@link #sendTCPDeferred} does, but in one deflate stream for
	 * the life of the connection rather than deflated alone, so each packet is compressed
	 * against the ones before it: a tick's position batches repeat most of the last
	 * tick's ids and high bytes, which a packet alone cannot see. About 13-15% less on the
	 * line for no more CPU (2026-11-02, UploadOptionsProbe). For packets with no secrets
	 * only: sizes in a window shared with a login token or a chat line could give the
	 * token away, which is why this is not simply how {@link #sendTCP} works.
	 */
	public void sendTCPStreamed(Packet packet) {
		if (isInactive()) {
			return;
		}
		String packetName = packet.getClass().getSimpleName();
		Integer key = table.idOf(packetName);
		if (key == null) {
			Log.debug("Cannot send unregistered packet: " + packetName);
			return;
		}
		int idBytes = idBytes(key);
		byte[] buf = MARSHAL.get();
		if (buf == null || buf.length < marshalBufferSize + idBytes) {
			buf = new byte[marshalBufferSize + idBytes];
			MARSHAL.set(buf);
		}
		writeId(key, buf, 0);
		int plain = packet.marshal(buf, idBytes);
		// The stream's order is the wire's, so both happen under the lock: a jump can hand a
		// connection between tick workers, and for a moment two may send to it.
		synchronized (streamLock) {
			if (isInactive()) {
				return;
			}
			if (streamDeflater == null) {
				streamDeflater = new Deflater(Deflater.BEST_SPEED, true);
			}
			streamDeflater.setInput(buf, 0, plain);
			ByteArrayOutputStream out = new ByteArrayOutputStream(plain / 2 + 64);
			byte[] tmp = CHUNK.get();
			int size;
			do {
				size = streamDeflater.deflate(tmp, 0, tmp.length, Deflater.SYNC_FLUSH);
				out.write(tmp, 0, size);
			} while (size == tmp.length);
			byte[] data = Arrays.copyOf(out.toByteArray(), out.size() - SYNC_TAIL.length);
			writeFrame(STREAM_FRAME_ID, data, packetName, true);
		}
	}

	private void send(Packet packet, boolean deferred) {
		if (isInactive()) {
			return;
		}

		Integer key = table.idOf(packet.getClass().getSimpleName());

		if (key == null) {
			Log.debug("Cannot send unregistered packet: " + packet.getClass().getSimpleName());
			return;
		}

		byte[] data = packetToBytes(compression, packet);

		if (data == null) {
			Log.debug("Failed to serialize packet: " + packet.getClass().getSimpleName());
			return;
		}

		writeFrame(key, data, packet.getClass().getSimpleName(), deferred);
	}

	/**
	 * Marshals, compresses and frames {@code packets} once, in order, for {@link #sendEncoded}
	 * on this connection or any other of the same end: they share its packet ids.
	 *
	 * @param name what the bandwidth counts call them
	 * @throws IllegalArgumentException for a packet whose class is not registered
	 */
	public EncodedPackets encode(String name, List<? extends Packet> packets) {
		List<byte[]> frames = new ArrayList<>(packets.size());
		for (Packet packet : packets) {
			Integer key = table.idOf(packet.getClass().getSimpleName());
			byte[] data = key == null ? null : packetToBytes(compression, packet);
			if (data == null) {
				throw new IllegalArgumentException("Cannot encode " + packet.getClass().getSimpleName());
			}
			frames.add(frame(key, data));
		}
		return new EncodedPackets(name, frames);
	}

	/**
	 * Sends what {@link #encode} made, a block of up to {@link #DEFERRED_FLUSH_BYTES} at a
	 * time: the next goes once the one before is on the socket, so however many
	 * connections are sent a lot at once, each holds one block and not all of it. Other
	 * packets sent meanwhile go between the blocks. {@code done} runs once, when the last
	 * is out or the connection is gone; it may run on the event loop, so it must be short.
	 */
	public void sendEncoded(EncodedPackets packets, Runnable done) {
		sendBlock(packets, 0, done);
	}

	private void sendBlock(EncodedPackets packets, int index, Runnable done) {
		if (index >= packets.blocks() || isInactive() || ctx == null) {
			done.run();
			return;
		}
		byte[] block = packets.block(index);
		countSent(packets.name(), block.length);
		// Wrapped, not copied, and shared by every connection it goes to: nothing writes to it.
		ctx.writeAndFlush(Unpooled.wrappedBuffer(block)).addListener(future -> {
			if (future.isSuccess()) {
				sendBlock(packets, index + 1, done);
			} else {
				Log.debug("TCP send failed: " + future.cause().getMessage() + " - " + packets.name() + ", block " + index);
				done.run();
			}
		});
	}

	/**
	 * One frame on the wire: two bytes of length, the id, then the compressed bytes. The
	 * length leaves out the id's first byte but counts its second, so the frame decoders
	 * on both ends, an older release's too, cut a frame the same way whatever its id.
	 */
	private static byte[] frame(int key, byte[] data) {
		int idBytes = idBytes(key);
		int length = idBytes - 1 + data.length;

		byte[] bytes = new byte[2 + idBytes + data.length];

		bytes[0] = (byte) (length >>> 8);
		bytes[1] = (byte) length;
		writeId(key, bytes, 2);
		System.arraycopy(data, 0, bytes, 2 + idBytes, data.length);
		return bytes;
	}

	/** Tracks bandwidth per packet type. */
	private void countSent(String packetName, int size) {
		packetBytesSent.computeIfAbsent(packetName, unused -> new long[2]);
		long[] stats = packetBytesSent.get(packetName);
		stats[0]++;
		stats[1] += size;
		totalBytesSent.addAndGet(size);
	}

	private void writeFrame(int key, byte[] data, String packetName, boolean deferred) {
		byte[] bytes = frame(key, data);

		int size = bytes.length;

		countSent(packetName, size);

		if (ctx == null) {
			Log.debug("TCP send failed (not connected) - Packet: " + packetName + ", Size: " + size + " bytes.");
		} else {
			// Wrapped, not copied: the array is this send's own and nothing touches it again.
			ChannelFuture future;
			if (deferred) {
				// Flushed first when this packet would take the unflushed bytes past one record.
				if (deferredBytes.get() + size > DEFERRED_FLUSH_BYTES && deferredBytes.getAndSet(0) > 0) {
					ctx.flush();
				}
				future = ctx.write(Unpooled.wrappedBuffer(bytes));
				deferredBytes.addAndGet(size);
			} else {
				future = ctx.writeAndFlush(Unpooled.wrappedBuffer(bytes));
			}

			future.addListener(new ChannelFutureListener() {
				@Override
				public void operationComplete(ChannelFuture future) {
					if (!future.isSuccess()) {
						Log.debug("TCP send failed: " + future.cause().getMessage() + " - Packet: " + packetName + ", Size: " + size + " bytes.");
					}
				}
			});
		}

		if (Log.isTraceEnabled()) Log.trace("Sent TCP packet: " + packetName + ", Size: " + size + " bytes.");
	}

	/**
	 * This method is used to set the list of acceptable classes that the Connection class can check against. It takes an ArrayList of Class<?> as a parameter and assigns it to the "clazzes" member variable of the Connection class.
	 * 
	 * @param clazzes
	 */
	public void setClazzes(HashMap<Integer, Class<?>> clazzes) {
		setPacketTable(new PacketTable(clazzes));
	}

	/** As {@link #setClazzes}, with a table many connections share. */
	public void setPacketTable(PacketTable table) {
		this.table = table;
	}

	protected void setConnectionID(long connectionID) {
		this.connectionID = connectionID;
	}

	public long getConnectionID() {
		return connectionID;
	}

	public long getUserID() {
		return userID;
	}

	public void setUserID(long userID) {
		this.userID = userID;
	}

	public T getConnectionObject() {
		return connectionObject;
	}

	public ChannelHandlerContext getCtx() {
		return ctx;
	}

	/**
	 * The address of the other end: for a connection a trusted proxy forwarded,
	 * the player's address from its PROXY header (see
	 * {@link ctu.core.server.ProxyHeaderHandler}), else the socket's own peer. Read
	 * a player's address through this, never {@code getCtx().channel().remoteAddress()},
	 * which behind a proxy is the proxy. Null before channelActive.
	 */
	public InetSocketAddress getRemoteAddress() {
		return ctx == null ? null : ProxyHeaderHandler.clientAddress(ctx.channel());
	}

	public boolean isInactive() {
		return inactive;
	}

	public void setInactive(boolean inactive) {
		this.inactive = inactive;
		if (inactive) {
			// A reconnect's grace period, and then the old generation's next collection, would
			// otherwise hold its native memory: the JDK frees it only with the object.
			synchronized (streamLock) {
				if (streamDeflater != null) {
					streamDeflater.end();
					streamDeflater = null;
				}
			}
		}
	}

	public void remove(Server<T> server) {
		server.removeConnection(connectionID);
	}

	public Map<String, long[]> getPacketBytesSent() {
		return packetBytesSent;
	}

	public long getTotalBytesSent() {
		return totalBytesSent.get();
	}

	public long getTotalBytesReceived() {
		return totalBytesReceived.get();
	}

	protected void addBytesReceived(int size) {
		totalBytesReceived.addAndGet(size);
	}
}
