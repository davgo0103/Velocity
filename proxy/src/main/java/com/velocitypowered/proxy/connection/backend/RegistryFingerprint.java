/*
 * Copyright (C) 2026 Velocity Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.velocitypowered.proxy.connection.backend;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.packet.config.KnownPacksPacket.KnownPack;
import io.netty.buffer.ByteBuf;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import net.kyori.adventure.nbt.BinaryTag;
import net.kyori.adventure.nbt.BinaryTagIO;
import net.kyori.adventure.nbt.ByteArrayBinaryTag;
import net.kyori.adventure.nbt.ByteBinaryTag;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import net.kyori.adventure.nbt.DoubleBinaryTag;
import net.kyori.adventure.nbt.FloatBinaryTag;
import net.kyori.adventure.nbt.IntArrayBinaryTag;
import net.kyori.adventure.nbt.IntBinaryTag;
import net.kyori.adventure.nbt.ListBinaryTag;
import net.kyori.adventure.nbt.LongArrayBinaryTag;
import net.kyori.adventure.nbt.LongBinaryTag;
import net.kyori.adventure.nbt.ShortBinaryTag;
import net.kyori.adventure.nbt.StringBinaryTag;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Fingerprints the synchronized registries a backend sends during the configuration phase: the
 * known packs it offers, every registry data packet and the tags.
 *
 * <p>A seamless transfer keeps the registries the client received from the previous server, and
 * chunk and entity packets refer to registry entries by numeric index. Two servers are only
 * interchangeable mid-play when their registries are identical <em>including entry order</em>,
 * which is what comparing these fingerprints checks: per registry, the ordered entry ids and the
 * data of every entry that is not taken from a known pack; the known pack list covers the
 * rest.</p>
 *
 * <p>Only what the client actually depends on is compared. Servers encode some content in
 * hash-map order, which differs between server processes even for identical data: the order in
 * which registries are sent, the order of tags, and the key order inside NBT compounds are
 * therefore normalized.</p>
 */
public final class RegistryFingerprint {

  private static final int MAX_LISTED_ENTRIES = 8;
  private static final String DIMENSION_TYPES = "minecraft:dimension_type";

  private final Map<String, String> parts = new TreeMap<>();
  private final Map<String, String> entries = new TreeMap<>();
  private final List<String> worldShapes = new ArrayList<>();

  /**
   * Adds the known packs the backend offered.
   *
   * @param packs the packs from the backend's known packs request
   */
  public void addKnownPacks(List<KnownPack> packs) {
    final Hasher hasher = new Hasher();
    hasher.putInt(packs.size());
    for (KnownPack pack : packs) {
      hasher.putString(pack.namespace());
      hasher.putString(pack.id());
      hasher.putString(pack.version());
    }
    parts.put("known-packs", hasher.finish());
  }

  /**
   * Adds one registry data packet.
   *
   * @param content the packet body, not consumed
   * @param version the protocol version of the connection
   */
  public void addRegistry(ByteBuf content, ProtocolVersion version) {
    if (version.noLessThan(ProtocolVersion.MINECRAFT_1_20_5)) {
      try {
        addParsedRegistry(content.duplicate(), version);
        return;
      } catch (RuntimeException e) {
        // Unexpected layout: fall back to comparing the raw bytes.
      }
    }
    final Hasher hasher = new Hasher();
    hasher.putBytes(content);
    parts.merge("registry " + parts.size(), hasher.finish(), (a, b) -> a + b);
  }

  /**
   * Registry data since 1.20.5: registry id, then the ordered entries, each an id and optional
   * NBT data (absent for entries the client takes from a known pack).
   */
  private void addParsedRegistry(ByteBuf in, ProtocolVersion version) {
    final String registry = ProtocolUtils.readString(in);
    final int count = ProtocolUtils.readVarInt(in);
    final Hasher order = new Hasher();
    order.putInt(count);
    final Map<String, String> data = new TreeMap<>();
    final List<String> shapes = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      final String id = ProtocolUtils.readString(in);
      order.putString(id);
      final Hasher entry = new Hasher();
      BinaryTag tag = null;
      if (in.readBoolean()) {
        tag = ProtocolUtils.readBinaryTag(in, version, BinaryTagIO.reader());
        canonical(entry, tag);
      } else {
        entry.putInt(-1); // from a known pack
      }
      data.put(id, entry.finish());
      if (DIMENSION_TYPES.equals(registry)) {
        shapes.add(worldShape(id, tag));
      }
    }
    if (in.isReadable()) {
      throw new IllegalStateException("trailing registry data");
    }
    if (DIMENSION_TYPES.equals(registry)) {
      worldShapes.clear();
      worldShapes.addAll(shapes);
    }
    final Hasher dataHasher = new Hasher();
    for (Map.Entry<String, String> entry : data.entrySet()) {
      dataHasher.putString(entry.getKey());
      dataHasher.putString(entry.getValue());
      entries.put(registry + ' ' + entry.getKey(), entry.getValue());
    }
    parts.put("registry " + registry + " order", order.finish());
    parts.put("registry " + registry + " data", dataHasher.finish());
  }

  /**
   * What a client's level of this dimension type is built for: the lowest block, the height and
   * whether there is sky light. A level takes chunks only from a world of the same shape.
   *
   * @return the shape, or an empty string if it cannot be told
   */
  private static String worldShape(String id, @Nullable BinaryTag tag) {
    if (tag instanceof CompoundBinaryTag type) {
      if (type.get("min_y") == null || type.get("height") == null
          || type.get("has_skylight") == null) {
        return "";
      }
      return type.getInt("min_y") + "/" + type.getInt("height")
          + (type.getBoolean("has_skylight") ? "/sky" : "/dark");
    }
    // From a known pack: the client's own copy of a vanilla type, the same since 1.18.
    return switch (id) {
      case "minecraft:overworld", "minecraft:overworld_caves" -> "-64/384/sky";
      case "minecraft:the_nether" -> "0/256/dark";
      case "minecraft:the_end" -> "0/256/end";
      default -> "";
    };
  }

  /**
   * Adds the tags update. Tags refer to registry entries by numeric index as well; they are
   * compared as sets.
   *
   * @param tags the decoded tags
   */
  public void addTags(Map<String, Map<String, int[]>> tags) {
    for (Map.Entry<String, Map<String, int[]>> registry : tags.entrySet()) {
      final Hasher hasher = new Hasher();
      final Map<String, int[]> sorted = new TreeMap<>(registry.getValue());
      hasher.putInt(sorted.size());
      for (Map.Entry<String, int[]> tag : sorted.entrySet()) {
        hasher.putString(tag.getKey());
        final int[] ids = tag.getValue().clone();
        Arrays.sort(ids);
        hasher.putInt(ids.length);
        for (int id : ids) {
          hasher.putInt(id);
        }
      }
      parts.put("tags " + registry.getKey(), hasher.finish());
    }
  }

  /**
   * Returns whether any registry data was added. A configuration phase without registry data
   * yields no usable fingerprint.
   *
   * @return true if at least one registry data packet was added
   */
  public boolean hasRegistries() {
    for (String key : parts.keySet()) {
      if (key.startsWith("registry ")) {
        return true;
      }
    }
    return false;
  }

  /**
   * Completes the fingerprint.
   *
   * @return the result
   */
  public Result finish() {
    final Hasher hasher = new Hasher();
    for (Map.Entry<String, String> part : parts.entrySet()) {
      hasher.putString(part.getKey());
      hasher.putString(part.getValue());
    }
    return new Result(hasher.finish(), Map.copyOf(parts), Map.copyOf(entries),
        List.copyOf(worldShapes));
  }

  /** Hashes an NBT tag with compound keys sorted; list and array order is kept. */
  private static void canonical(Hasher hasher, BinaryTag tag) {
    hasher.putInt(tag.type().id());
    switch (tag) {
      case CompoundBinaryTag compound -> {
        final Set<String> keys = new TreeSet<>(compound.keySet());
        hasher.putInt(keys.size());
        for (String key : keys) {
          hasher.putString(key);
          canonical(hasher, Objects.requireNonNull(compound.get(key)));
        }
      }
      case ListBinaryTag list -> {
        hasher.putInt(list.size());
        for (BinaryTag element : list) {
          canonical(hasher, element);
        }
      }
      case StringBinaryTag string -> hasher.putString(string.value());
      case ByteBinaryTag value -> hasher.putInt(value.value());
      case ShortBinaryTag value -> hasher.putInt(value.value());
      case IntBinaryTag value -> hasher.putInt(value.value());
      case LongBinaryTag value -> hasher.putLong(value.value());
      case FloatBinaryTag value -> hasher.putInt(Float.floatToIntBits(value.value()));
      case DoubleBinaryTag value -> hasher.putLong(Double.doubleToLongBits(value.value()));
      case ByteArrayBinaryTag array -> {
        hasher.putInt(array.size());
        for (byte b : array.value()) {
          hasher.putInt(b);
        }
      }
      case IntArrayBinaryTag array -> {
        hasher.putInt(array.size());
        for (int i : array.value()) {
          hasher.putInt(i);
        }
      }
      case LongArrayBinaryTag array -> {
        hasher.putInt(array.size());
        for (long l : array.value()) {
          hasher.putLong(l);
        }
      }
      default -> { } // end tag: the type id says it all
    }
  }

  /**
   * A completed fingerprint.
   *
   * @param hash    the overall hash, equal for interchangeable registries
   * @param parts   the hash of each part (known packs, each registry's order and data, tags)
   * @param entries the data hash of each registry entry, for diagnostics
   * @param worldShapes per dimension type, in registry order, the lowest block, the height and
   *                    the sky light of its worlds; an empty string where that is unknown
   */
  public record Result(String hash, Map<String, String> parts, Map<String, String> entries,
                       List<String> worldShapes) {

    /**
     * Tells whether a client's level of one dimension type can show a world of another as it is:
     * both are equally deep and high and lit alike. Otherwise the client cannot read the
     * world's chunks and has to build a new level.
     *
     * @param type  the registry id of the dimension type of the client's level
     * @param other the registry id of the dimension type of the world to show
     * @return true if both are known and alike
     */
    public boolean sameWorldShape(int type, int other) {
      if (type == other) {
        return true;
      }
      if (type < 0 || other < 0 || type >= worldShapes.size() || other >= worldShapes.size()) {
        return false;
      }
      return !worldShapes.get(type).isEmpty()
          && worldShapes.get(type).equals(worldShapes.get(other));
    }

    /**
     * Checks whether a client holding these registries can be hot-swapped to a server
     * synchronizing {@code other}.
     *
     * @param other the other fingerprint, may be null (unknown)
     * @return true if identical
     */
    public boolean matches(@Nullable Result other) {
      return other != null && hash.equals(other.hash);
    }

    /**
     * Describes what differs from another fingerprint, for diagnostics: the differing parts and
     * the first differing registry entries.
     *
     * @param other the other fingerprint
     * @return the names of the differing parts and entries, sorted
     */
    public List<String> differingParts(Result other) {
      final List<String> differing = differing(parts, other.parts, Integer.MAX_VALUE);
      differing.addAll(differing(entries, other.entries, MAX_LISTED_ENTRIES));
      return differing;
    }

    private static List<String> differing(Map<String, String> a, Map<String, String> b,
        int limit) {
      final Set<String> keys = new TreeSet<>(a.keySet());
      keys.addAll(b.keySet());
      final List<String> result = new ArrayList<>();
      for (String key : keys) {
        if (!Objects.equals(a.get(key), b.get(key))) {
          if (result.size() == limit) {
            result.add("...");
            break;
          }
          result.add(key);
        }
      }
      return result;
    }
  }

  private static final class Hasher {

    private final MessageDigest digest;

    Hasher() {
      try {
        this.digest = MessageDigest.getInstance("SHA-256");
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException("SHA-256 is always available", e);
      }
    }

    void putBytes(ByteBuf content) {
      putInt(content.readableBytes());
      if (content.hasArray()) {
        digest.update(content.array(), content.arrayOffset() + content.readerIndex(),
            content.readableBytes());
      } else {
        digest.update(content.nioBuffer());
      }
    }

    void putString(String value) {
      final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
      putInt(bytes.length);
      digest.update(bytes);
    }

    void putInt(int value) {
      digest.update((byte) (value >>> 24));
      digest.update((byte) (value >>> 16));
      digest.update((byte) (value >>> 8));
      digest.update((byte) value);
    }

    void putLong(long value) {
      putInt((int) (value >>> 32));
      putInt((int) value);
    }

    String finish() {
      return HexFormat.of().formatHex(digest.digest(), 0, 12);
    }
  }
}
