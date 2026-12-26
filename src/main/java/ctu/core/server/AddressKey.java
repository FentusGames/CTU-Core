package ctu.core.server;

import java.net.InetAddress;

/**
 * What a limit per source address counts by. An IPv4 address is itself; an IPv6
 * address is its /64, since one subscriber is normally handed a whole /64 and could
 * otherwise take a fresh address, and a fresh limit, for every connection.
 */
public final class AddressKey {

	private AddressKey() {
	}

	/** Java already hands an IPv4-mapped IPv6 address ({@code ::ffff:a.b.c.d}) over as the IPv4 one. */
	public static String of(InetAddress address) {
		byte[] b = address.getAddress();
		if (b.length != 16) {
			return "v4:" + address.getHostAddress();
		}
		return prefix(b, 8);
	}

	/**
	 * The /48 an IPv6 address is in, the largest block one site is normally handed: 65,536 of the
	 * networks {@link #of} counts by. Null for an IPv4 address, which has no such block.
	 */
	public static String siteOf(InetAddress address) {
		byte[] b = address.getAddress();
		return b.length == 16 ? prefix(b, 6) : null;
	}

	/** The first {@code bytes} of an IPv6 address, as the network they name. */
	private static String prefix(byte[] b, int bytes) {
		StringBuilder key = new StringBuilder("v6:");
		for (int i = 0; i < bytes; i += 2) {
			if (i > 0) key.append(':');
			key.append(Integer.toHexString(((b[i] & 0xff) << 8) | (b[i + 1] & 0xff)));
		}
		return key.append("::/").append(bytes * 8).toString();
	}
}
