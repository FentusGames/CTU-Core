package ctu.core.abstracts;

import java.util.HashMap;
import java.util.Map;

/**
 * The packet classes one end has registered, by id and by name. Made once and only read
 * after that, so every connection of a server shares one.
 */
public final class PacketTable {

	static final PacketTable EMPTY = new PacketTable(Map.of());

	private final Map<Integer, Class<?>> classes;
	private final Map<String, Integer> ids = new HashMap<>();

	public PacketTable(Map<Integer, Class<?>> registered) {
		classes = new HashMap<>(registered);
		classes.forEach((id, clazz) -> ids.put(clazz.getSimpleName(), id));
	}

	/** The class with this id, or null. */
	Class<?> classOf(int id) {
		return classes.get(id);
	}

	/** The id of the packet class with this simple name, or null when it is not registered. */
	Integer idOf(String simpleName) {
		return ids.get(simpleName);
	}

	public int size() {
		return classes.size();
	}
}
