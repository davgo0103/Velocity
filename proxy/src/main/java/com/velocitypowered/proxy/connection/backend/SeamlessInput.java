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

import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.StateRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * Remembers what the client last told a server about its own doing (sprinting, the keys held)
 * and tells it to the server the client is hot-swapped to. The client reports each of these only
 * when it changes and keeps its player object across a hot-swap, so it would never say it again:
 * the target would take a sprinting player for a walking one and send back a walking speed, at
 * which the client then runs with its sprint key held.
 *
 * <p>Gliding is not told. A server starts a glide only for a player it knows to be in the air
 * with wings on, and what a target knows at that moment is an old player file: the data plugin
 * of a network applies the inventory a moment later. It would decline nearly every time. So a
 * hot-swap ends the glide on the client instead, as a regular switch does, and the player
 * spreads the wings again.</p>
 *
 * <p>Not thread-safe: used on the player's event loop only.</p>
 */
public final class SeamlessInput {

  private static final int FLAG_SHIFT = 0x02;
  private static final int FLAG_SPRINTING = 0x08;
  private static final int KEY_SHIFT = 0x20;
  // Player Command actions as numbered since 1.21.6, see SeamlessPacketIds.Table.playerCommand.
  private static final int START_SPRINTING = 1;
  private static final int STOP_SPRINTING = 2;
  private static final int PRESS_SHIFT_KEY = 0;
  private static final int RELEASE_SHIFT_KEY = 1;

  private boolean sprinting;
  private boolean shiftCommand;
  private int keys;
  /** The client reloads its world; the target ignores input until the client says it has. */
  private boolean awaitingLoaded;
  /** The shared flags the server last sent the player about himself: what it knows of him. */
  private int serverFlags;

  /** Forgets everything: the client has a new player object (JoinGame). */
  public void reset() {
    sprinting = false;
    shiftCommand = false;
    keys = 0;
    awaitingLoaded = false;
    serverFlags = 0;
  }

  /**
   * Notes a Respawn on its way to the client, which makes it a new player object.
   *
   * @param buf the raw packet; left untouched
   */
  void observeRespawn(ByteBuf buf) {
    // The last byte says what the new player keeps; bit 1 is its entity data and input.
    if (buf.readableBytes() > 1 && (buf.getByte(buf.writerIndex() - 1) & 0x02) == 0) {
      reset();
    }
  }

  /**
   * Notes the shared flags a server sends the player about himself: its answer to being told
   * that he sprints or ducks. Entries come in ascending order, so the flags lead if they are
   * there.
   *
   * @param buf      the raw Set Entity Data packet as the client gets it; left untouched
   * @param clientId the entity id the client knows itself by
   */
  void observeEntityData(ByteBuf buf, int clientId) {
    try {
      final ByteBuf in = buf.duplicate();
      ProtocolUtils.readVarInt(in); // packet id
      if (ProtocolUtils.readVarInt(in) == clientId && in.readableBytes() >= 3
          && in.readUnsignedByte() == 0 && in.readUnsignedByte() == 0) {
        serverFlags = in.readUnsignedByte();
      }
    } catch (RuntimeException e) {
      // Malformed: ignore.
    }
  }

  /**
   * The shared flags of the client's own player that a hot-swap keeps: the ones the client sets
   * itself and the target is told of. Every other one (burning, glowing, gliding) is the
   * server's to set, and the target does so if it applies.
   *
   * @return the flags byte
   */
  public int flags() {
    return (sprinting ? FLAG_SPRINTING : 0)
        | ((keys & KEY_SHIFT) != 0 || shiftCommand ? FLAG_SHIFT : 0);
  }

  /**
   * Notes a raw packet from the client.
   *
   * @param buf the raw packet; left untouched
   * @param ids the packet ids of the connection's version
   */
  public void observeServerbound(ByteBuf buf, SeamlessPacketIds.Table ids) {
    final SeamlessPacketIds.Serverbound packets = ids.serverbound();
    final int packetId = SeamlessPacketIds.peekVarInt(buf);
    try {
      if (packetId < 0) {
        return;
      }
      if (packetId == packets.playerCommand()) {
        final ByteBuf in = buf.duplicate();
        ProtocolUtils.readVarInt(in); // packet id
        ProtocolUtils.readVarInt(in); // entity id, which no server reads
        final int action = ProtocolUtils.readVarInt(in);
        if (action == ids.playerCommand(START_SPRINTING)) {
          sprinting = true;
        } else if (action == ids.playerCommand(STOP_SPRINTING)) {
          sprinting = false;
        } else if (ids.shiftIsCommand() && action == PRESS_SHIFT_KEY) {
          shiftCommand = true;
        } else if (ids.shiftIsCommand() && action == RELEASE_SHIFT_KEY) {
          shiftCommand = false;
        }
      } else if (packetId == packets.playerInput() && buf.readableBytes() >= 2) {
        keys = buf.getUnsignedByte(buf.writerIndex() - 1);
      }
    } catch (RuntimeException e) {
      // Malformed: ignore, the server will judge it.
    }
  }

  /**
   * Called after a hot-swap, once the target reads what the client sends.
   *
   * @param target       the connection to the target
   * @param ids          the packet ids of the connection's version
   * @param backendId    the entity id the target knows the player by
   * @param clientLoaded whether the target has been told that the client has loaded its world;
   *                     if not, the client will say so itself and the telling waits for that
   */
  public void hotSwapped(MinecraftConnection target, SeamlessPacketIds.Table ids, int backendId,
      boolean clientLoaded) {
    awaitingLoaded = !clientLoaded && (sprinting || shiftCommand || keys != 0);
    serverFlags = 0; // another server now, which knows nothing yet
    if (clientLoaded) {
      tell(target, ids, backendId, false);
    }
  }

  /**
   * Whether the client's own "player loaded" is being waited for.
   *
   * @return true if {@link #loaded} is to be called once that packet has been written
   */
  public boolean awaitsLoaded() {
    return awaitingLoaded;
  }

  /**
   * Called once the client's own "player loaded" has been written to the server.
   *
   * @param target    the connection to the server
   * @param ids       the packet ids of the connection's version
   * @param backendId the entity id the server knows the player by
   */
  public void loaded(MinecraftConnection target, SeamlessPacketIds.Table ids, int backendId) {
    if (awaitingLoaded) {
      awaitingLoaded = false;
      tell(target, ids, backendId, false);
    }
  }

  /**
   * Tells a server what the client is doing right now.
   *
   * @param target    the connection to the server
   * @param ids       the packet ids of the connection's version
   * @param backendId the entity id the server knows the player by
   * @param again     whether this is a second telling, in case the first was dropped. The keys
   *                  are told again as they are (a server takes an input it already has for no
   *                  change), sprinting and ducking only if the server has not answered with
   *                  the flag yet: a plugin would see the player start a second time.
   */
  public void tell(MinecraftConnection target, SeamlessPacketIds.Table ids, int backendId,
      boolean again) {
    if (target.isClosed() || target.getState() != StateRegistry.PLAY) {
      return; // gone, or back in configuration, where none of these packets exists
    }
    final SeamlessPacketIds.Serverbound packets = ids.serverbound();
    if (packets.playerInput() >= 0 && keys != 0) {
      final ByteBuf input = Unpooled.buffer();
      ProtocolUtils.writeVarInt(input, packets.playerInput());
      target.delayedWrite(input.writeByte(keys));
    }
    if (shiftCommand && !(again && (serverFlags & FLAG_SHIFT) != 0)) {
      target.delayedWrite(command(ids, backendId, PRESS_SHIFT_KEY));
    }
    if (sprinting && !(again && (serverFlags & FLAG_SPRINTING) != 0)) {
      target.delayedWrite(command(ids, backendId, ids.playerCommand(START_SPRINTING)));
    }
    target.flush();
  }

  private static ByteBuf command(SeamlessPacketIds.Table ids, int entityId, int action) {
    final ByteBuf out = Unpooled.buffer();
    ProtocolUtils.writeVarInt(out, ids.serverbound().playerCommand());
    ProtocolUtils.writeVarInt(out, entityId);
    ProtocolUtils.writeVarInt(out, action);
    ProtocolUtils.writeVarInt(out, 0); // jump strength, for another action
    return out;
  }
}
