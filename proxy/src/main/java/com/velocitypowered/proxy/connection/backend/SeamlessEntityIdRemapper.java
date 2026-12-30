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

import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_ADD_ENTITY;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_ENTITY_DATA;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_ENTITY_SOUND;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_LEADING_INT;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_LEADING_VARINT;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_LEADING_VARINT_PLUS_ONE;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_NONE;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_PASSENGERS;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_TWO_INTS;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_TWO_VARINTS;
import static com.velocitypowered.proxy.connection.backend.SeamlessPacketIds.LAYOUT_VARINT_LIST;

import com.velocitypowered.proxy.protocol.ProtocolUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.Int2ByteMap;
import it.unimi.dsi.fastutil.ints.Int2ByteOpenHashMap;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Translates the player's own entity id after a seamless transfer.
 *
 * <p>A hot-swap sends the client no JoinGame, so the client keeps the entity id it was given by
 * the first server, while the new backend refers to the player by its own id. Packets about the
 * player (entity events such as the operator permission level, attributes, mob effects,
 * knockback, the death screen, riding, sounds that follow the player) would otherwise be ignored
 * by the client. This remapper
 * swaps the two ids in both directions: the backend's id for the player becomes the client's,
 * and a backend entity that happens to use the client's id is moved onto the backend's player id
 * (which the backend never uses for anything the client sees), so it cannot replace the player
 * on the client.</p>
 *
 * <p>Only the packets listed in {@link SeamlessPacketIds} are translated; their layouts are fixed
 * prefixes, so a rewrite touches a few bytes and copies the rest. Packets that do not mention
 * either id are returned unchanged without copying.</p>
 *
 * <p>A few entities name another entity inside their own packets: the owner of a fishing bobber
 * or a firework rocket in Add Entity, and in their entity data the entity a rocket is attached
 * to, the one a bobber has hooked and the one a guardian aims at. Without the player's id there
 * the client throws its own bobber away, gets no boost from its rocket and sees no beam. Entity
 * data cannot be told apart by its bytes alone, so the type of these entities is remembered from
 * their Add Entity and only their packets are looked into.</p>
 *
 * <p>Not thread-safe: used on the player's event loop only.</p>
 */
public final class SeamlessEntityIdRemapper {

  private static final byte ROCKET = 1;
  private static final byte BOBBER = 2;
  private static final byte GUARDIAN = 3;
  private static final int MAX_TYPED_ENTITIES = 4096;
  private static final int END_OF_ENTITY_DATA = 0xFF;
  private static final int INT_SERIALIZER = 1;
  private static final int BOOLEAN_SERIALIZER = 8;

  private final int clientId;
  private final int backendId;
  private final SeamlessPacketIds.Table table;
  /** Entities of the kinds above that the backend has spawned, by the backend's id. */
  private final Int2ByteMap typed = new Int2ByteOpenHashMap();

  /**
   * Creates a remapper.
   *
   * @param clientId  the entity id the client believes the player has
   * @param backendId the entity id the current backend gave the player
   * @param table     the connection's packet id table
   */
  public SeamlessEntityIdRemapper(int clientId, int backendId, SeamlessPacketIds.Table table) {
    this.clientId = clientId;
    this.backendId = backendId;
    this.table = table;
  }

  /**
   * Creates a remapper, or returns null if the two ids are equal (nothing to translate).
   *
   * @param clientId  the entity id the client believes the player has
   * @param backendId the entity id the current backend gave the player
   * @param table     the connection's packet id table, or null if unsupported
   * @return the remapper, or null
   */
  public static @Nullable SeamlessEntityIdRemapper create(int clientId, int backendId,
      SeamlessPacketIds.@Nullable Table table) {
    if (clientId == backendId || table == null) {
      return null;
    }
    return new SeamlessEntityIdRemapper(clientId, backendId, table);
  }

  public int clientId() {
    return clientId;
  }

  public int backendId() {
    return backendId;
  }

  /**
   * Maps an entity id between the backend's and the client's view (the mapping is its own
   * inverse).
   *
   * @param id the entity id
   * @return the translated id
   */
  public int map(int id) {
    if (id == backendId) {
      return clientId;
    }
    if (id == clientId) {
      return backendId;
    }
    return id;
  }

  /**
   * Translates a raw backend-to-client packet.
   *
   * @param buf the raw packet, readerIndex at the packet id; not released
   * @return {@code buf} itself if unchanged, otherwise a new buffer owned by the caller
   */
  public ByteBuf rewriteClientbound(ByteBuf buf) {
    return rewrite(buf, table.clientboundLayout(SeamlessPacketIds.peekVarInt(buf)));
  }

  /**
   * Translates a raw client-to-backend packet.
   *
   * @param buf the raw packet, readerIndex at the packet id; not released
   * @return {@code buf} itself if unchanged, otherwise a new buffer owned by the caller
   */
  public ByteBuf rewriteServerbound(ByteBuf buf) {
    return rewrite(buf, table.serverboundLayout(SeamlessPacketIds.peekVarInt(buf)));
  }

  private ByteBuf rewrite(ByteBuf buf, byte layout) {
    if (layout == LAYOUT_NONE) {
      return buf;
    }
    ByteBuf out = null;
    try {
      final ByteBuf probe = buf.duplicate();
      ProtocolUtils.readVarInt(probe);
      if (!transform(probe, null, layout)) {
        return buf;
      }
      final ByteBuf in = buf.duplicate();
      out = buf.alloc().buffer(buf.readableBytes() + 8);
      ProtocolUtils.writeVarInt(out, ProtocolUtils.readVarInt(in));
      transform(in, out, layout);
      out.writeBytes(in);
      return out;
    } catch (RuntimeException e) {
      // Malformed packet: forward it untouched, the receiver will judge it.
      if (out != null) {
        out.release();
      }
      return buf;
    }
  }

  /**
   * Reads the entity-id fields of a packet body and, when {@code out} is non-null, writes them
   * translated. Non-short-circuit {@code |} keeps every field consumed.
   */
  private boolean transform(ByteBuf in, @Nullable ByteBuf out, byte layout) {
    return switch (layout) {
      case LAYOUT_LEADING_VARINT -> varInt(in, out);
      case LAYOUT_LEADING_VARINT_PLUS_ONE -> {
        final int value = ProtocolUtils.readVarInt(in);
        final int mapped = value == 0 ? 0 : map(value - 1) + 1;
        if (out != null) {
          ProtocolUtils.writeVarInt(out, mapped);
        }
        yield mapped != value;
      }
      case LAYOUT_ADD_ENTITY -> addEntity(in, out);
      case LAYOUT_ENTITY_DATA -> entityData(in, out);
      case LAYOUT_LEADING_INT -> intField(in, out);
      case LAYOUT_TWO_INTS -> intField(in, out) | intField(in, out);
      case LAYOUT_TWO_VARINTS -> varInt(in, out) | varInt(in, out);
      case LAYOUT_PASSENGERS -> varInt(in, out) | varIntList(in, out);
      case LAYOUT_VARINT_LIST -> {
        forgetRemoved(in);
        yield varIntList(in, out);
      }
      case LAYOUT_ENTITY_SOUND -> {
        copy(in, out, soundLength(in));
        yield varInt(in, out);
      }
      default -> false;
    };
  }

  /**
   * Add Entity: the entity's id, and for a bobber or a rocket also its owner's id in the trailing
   * data field. Other types use that field for something else (a falling block's state, the
   * facing of a frame).
   */
  private boolean addEntity(ByteBuf in, @Nullable ByteBuf out) {
    final SeamlessPacketIds.Entities types = table.entities();
    final int ownerOffset = types == null ? -1 : ownerOffset(in, types);
    if (ownerOffset < 0) {
      return varInt(in, out);
    }
    final int start = in.readerIndex();
    boolean changed = varInt(in, out);
    copy(in, out, ownerOffset - (in.readerIndex() - start));
    changed |= varInt(in, out);
    return changed;
  }

  /**
   * Notes an entity of a kind whose packets are looked into, and finds its owner's id.
   *
   * @return the offset of the owner's id from the reader index, or -1 if the entity has none or
   *     the packet is not laid out as expected
   */
  private int ownerOffset(ByteBuf in, SeamlessPacketIds.Entities types) {
    final ByteBuf probe = in.duplicate();
    final int id = ProtocolUtils.readVarInt(probe);
    probe.skipBytes(16); // UUID
    final int type = ProtocolUtils.readVarInt(probe);
    final byte kind = type == types.fireworkRocket() ? ROCKET
        : type == types.fishingBobber() ? BOBBER
        : type == types.guardian() || type == types.elderGuardian() ? GUARDIAN : 0;
    if (kind == 0) {
      return -1;
    }
    if (typed.size() < MAX_TYPED_ENTITIES) {
      typed.put(id, kind);
    }
    if (kind == GUARDIAN) {
      return -1;
    }
    probe.skipBytes(3 * Double.BYTES); // position
    if (table.addEntityDataLast()) {
      // Velocity as an LpVec3: one zero byte, or six bytes and a VarInt if bit 2 says so.
      final int first = probe.readUnsignedByte();
      if (first != 0) {
        probe.skipBytes(5);
        if ((first & 0x04) != 0) {
          ProtocolUtils.readVarInt(probe);
        }
      }
    }
    probe.skipBytes(3); // rotations
    final int offset = probe.readerIndex() - in.readerIndex();
    ProtocolUtils.readVarInt(probe);
    // Before 1.21.9 the velocity follows as three shorts.
    return probe.readableBytes() == (table.addEntityDataLast() ? 0 : 3 * Short.BYTES)
        ? offset : -1;
  }

  /**
   * Set Entity Data: the entity's id, and for the entities remembered from Add Entity the id
   * held by one of their entries. Entries are written in ascending order, so that entry is at
   * the end of the packet or has one known entry behind it; everything ahead of it (an item, a
   * name) cannot be skipped over without knowing every serializer.
   */
  private boolean entityData(ByteBuf in, @Nullable ByteBuf out) {
    final int id = ProtocolUtils.readVarInt(in.duplicate());
    boolean changed = varInt(in, out);
    final byte kind = typed.get(id);
    final SeamlessPacketIds.Entities types = table.entities();
    if (kind == 0 || types == null) {
      return changed;
    }
    // index, serializer, what is added to the id, the entry that may follow
    final boolean found = switch (kind) {
      case ROCKET -> reference(in, out, 9, types.optionalIntSerializer(), 1, 10);
      case BOBBER -> reference(in, out, 8, INT_SERIALIZER, 1, 9);
      default -> reference(in, out, 17, INT_SERIALIZER, 0, -1);
    };
    return changed | found;
  }

  /**
   * Translates an entity data entry that refers to the player, if the packet ends with one.
   *
   * @param index      the entry's index
   * @param serializer the entry's serializer
   * @param offset     what the entry adds to the entity id it holds
   * @param next       the index of the boolean entry that may follow, or -1 if none can
   */
  private boolean reference(ByteBuf in, @Nullable ByteBuf out, int index, int serializer,
      int offset, int next) {
    return reference(in, out, index, serializer, offset, next, backendId)
        || reference(in, out, index, serializer, offset, next, clientId);
  }

  private boolean reference(ByteBuf in, @Nullable ByteBuf out, int index, int serializer,
      int offset, int next, int id) {
    final ByteBuf entry = Unpooled.buffer(16);
    entry.writeByte(index);
    ProtocolUtils.writeVarInt(entry, serializer);
    final int head = entry.writerIndex();
    ProtocolUtils.writeVarInt(entry, id + offset);
    final int length = entry.writerIndex();
    for (int tail = 0; tail < (next < 0 ? 1 : 3); tail++) {
      entry.writerIndex(length);
      if (tail > 0) {
        entry.writeByte(next).writeByte(BOOLEAN_SERIALIZER).writeByte(tail - 1);
      }
      entry.writeByte(END_OF_ENTITY_DATA);
      final int at = in.writerIndex() - entry.readableBytes();
      if (at >= in.readerIndex()
          && ByteBufUtil.equals(in, at, entry, 0, entry.readableBytes())) {
        if (out != null) {
          out.writeBytes(in, at - in.readerIndex() + head); // up to the entry's value
          ProtocolUtils.writeVarInt(out, map(id) + offset);
          in.skipBytes(length - head);
        }
        return true;
      }
    }
    return false;
  }

  /** Forgets the entities a Remove Entities packet takes away. */
  private void forgetRemoved(ByteBuf in) {
    if (typed.isEmpty()) {
      return;
    }
    final ByteBuf probe = in.duplicate();
    final int count = ProtocolUtils.readVarInt(probe);
    for (int i = 0; i < count && probe.isReadable(); i++) {
      typed.remove(ProtocolUtils.readVarInt(probe));
    }
  }

  /** Length of an Entity Sound's fields ahead of the entity id: the sound and its source. */
  private static int soundLength(ByteBuf in) {
    final ByteBuf probe = in.duplicate();
    if (ProtocolUtils.readVarInt(probe) == 0) { // not a registered sound: written out in place
      probe.skipBytes(ProtocolUtils.readVarInt(probe)); // name
      if (probe.readBoolean()) {
        probe.skipBytes(Float.BYTES); // fixed range
      }
    }
    ProtocolUtils.readVarInt(probe); // source
    return probe.readerIndex() - in.readerIndex();
  }

  private static void copy(ByteBuf in, @Nullable ByteBuf out, int length) {
    if (out != null) {
      out.writeBytes(in, length);
    } else {
      in.skipBytes(length);
    }
  }

  private boolean varInt(ByteBuf in, @Nullable ByteBuf out) {
    final int id = ProtocolUtils.readVarInt(in);
    final int mapped = map(id);
    if (out != null) {
      ProtocolUtils.writeVarInt(out, mapped);
    }
    return mapped != id;
  }

  private boolean intField(ByteBuf in, @Nullable ByteBuf out) {
    final int id = in.readInt();
    final int mapped = map(id);
    if (out != null) {
      out.writeInt(mapped);
    }
    return mapped != id;
  }

  private boolean varIntList(ByteBuf in, @Nullable ByteBuf out) {
    final int count = ProtocolUtils.readVarInt(in);
    if (count < 0 || count > in.readableBytes()) {
      throw new IllegalArgumentException("bad entity id list length " + count);
    }
    if (out != null) {
      ProtocolUtils.writeVarInt(out, count);
    }
    boolean changed = false;
    for (int i = 0; i < count; i++) {
      changed |= varInt(in, out);
    }
    return changed;
  }
}
