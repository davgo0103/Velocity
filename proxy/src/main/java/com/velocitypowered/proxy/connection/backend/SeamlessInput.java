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
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * Remembers what the client last told a server about its own doing (sprinting, the keys held,
 * gliding) and tells it to the server the client is hot-swapped to. The client reports each of
 * these only when it changes and keeps its player object across a hot-swap, so it would never
 * say it again: the target would take a sprinting player for a walking one and send back a
 * walking speed, and take a gliding player for a falling one.
 *
 * <p>Gliding needs care. The server starts a glide only for a player it knows to be in the air
 * with wings on, and what it knows right after the join is what its player file says until the
 * client has confirmed the teleport and moved once. If the server declines, it says so and the
 * client stops gliding as well, which is still better than the two disagreeing.</p>
 *
 * <p>Not thread-safe: used on the player's event loop only.</p>
 */
public final class SeamlessInput {

  private static final int FLAG_SHIFT = 0x02;
  private static final int FLAG_SPRINTING = 0x08;
  private static final int FLAG_GLIDING = 0x80;
  private static final int KEY_SHIFT = 0x20;
  // Player Command actions as numbered since 1.21.6, see SeamlessPacketIds.Table.playerCommand.
  private static final int START_SPRINTING = 1;
  private static final int STOP_SPRINTING = 2;
  private static final int START_FALL_FLYING = 6;
  private static final int PRESS_SHIFT_KEY = 0;
  private static final int RELEASE_SHIFT_KEY = 1;

  private enum Replay {
    /** Nothing to tell. */
    NONE,
    /** The client reloads its world; the target ignores input until the client says it has. */
    AWAITING_LOADED,
    /** Gliding: the client has yet to confirm the target's teleport. */
    AWAITING_TELEPORT,
    /** Gliding: the client has yet to send a movement the target will read. */
    AWAITING_MOVE
  }

  private boolean sprinting;
  private boolean shiftCommand;
  private int keys;
  private boolean gliding;
  private Replay replay = Replay.NONE;
  private boolean onGround;

  /** Forgets everything: the client has a new player object (JoinGame). */
  public void reset() {
    sprinting = false;
    shiftCommand = false;
    keys = 0;
    gliding = false;
    replay = Replay.NONE;
  }

  /**
   * Notes a Respawn on its way to the client, which makes it a new player object.
   *
   * @param buf the raw packet; left untouched
   */
  void observeRespawn(ByteBuf buf) {
    gliding = false;
    // The last byte says what the new player keeps; bit 1 is its entity data and input.
    if (buf.readableBytes() > 1 && (buf.getByte(buf.writerIndex() - 1) & 0x02) == 0) {
      sprinting = false;
      shiftCommand = false;
      keys = 0;
      replay = Replay.NONE;
    }
  }

  /**
   * Notes the shared flags a server sends the player about itself, the only word there is that
   * a glide has ended. Entries come in ascending order, so the flags lead if they are there.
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
        gliding = (in.readUnsignedByte() & FLAG_GLIDING) != 0;
      }
    } catch (RuntimeException e) {
      // Malformed: ignore.
    }
  }

  /**
   * The shared flags of the client's own player that a hot-swap keeps: the ones the client sets
   * itself or that the target is told of.
   *
   * @return the flags byte
   */
  public int flags() {
    return (sprinting ? FLAG_SPRINTING : 0) | (gliding ? FLAG_GLIDING : 0)
        | ((keys & KEY_SHIFT) != 0 || shiftCommand ? FLAG_SHIFT : 0);
  }

  /**
   * Notes a raw packet from the client.
   *
   * @param buf the raw packet; left untouched
   * @param ids the packet ids of the connection's version
   * @return whether {@link #forwarded} is to be called once the packet has been written to the
   *     server
   */
  public boolean observeServerbound(ByteBuf buf, SeamlessPacketIds.Table ids) {
    final SeamlessPacketIds.Serverbound packets = ids.serverbound();
    final int packetId = SeamlessPacketIds.peekVarInt(buf);
    try {
      if (packetId < 0) {
        return false;
      } else if (packetId == packets.playerCommand()) {
        final ByteBuf in = buf.duplicate();
        ProtocolUtils.readVarInt(in); // packet id
        ProtocolUtils.readVarInt(in); // entity id, which no server reads
        final int action = ProtocolUtils.readVarInt(in);
        if (action == ids.playerCommand(START_SPRINTING)) {
          sprinting = true;
        } else if (action == ids.playerCommand(STOP_SPRINTING)) {
          sprinting = false;
        } else if (action == ids.playerCommand(START_FALL_FLYING)) {
          gliding = true;
        } else if (ids.shiftIsCommand() && action == PRESS_SHIFT_KEY) {
          shiftCommand = true;
        } else if (ids.shiftIsCommand() && action == RELEASE_SHIFT_KEY) {
          shiftCommand = false;
        }
      } else if (packetId == packets.playerInput() && buf.readableBytes() >= 2) {
        keys = buf.getUnsignedByte(buf.writerIndex() - 1);
      } else if (replay == Replay.AWAITING_TELEPORT
          && packetId == packets.acceptTeleportation()) {
        replay = Replay.AWAITING_MOVE;
      } else if (replay == Replay.AWAITING_MOVE && packetId >= packets.movePos()
          && packetId <= packets.moveStatusOnly()) {
        // All four movement packets end with the flags; bit 0 is "on ground".
        onGround = (buf.getByte(buf.writerIndex() - 1) & 0x01) != 0;
        return true;
      }
    } catch (RuntimeException e) {
      // Malformed: ignore, the server will judge it.
    }
    return false;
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
    if (!clientLoaded) {
      replay = sprinting || shiftCommand || keys != 0 || gliding
          ? Replay.AWAITING_LOADED : Replay.NONE;
    } else if (gliding) {
      // Everything waits for the glide: the target answers any of these with the whole flags
      // byte, and one sent ahead of the glide would tell the client that it glides no more.
      replay = Replay.AWAITING_TELEPORT;
    } else {
      replay = Replay.NONE;
      tell(target, ids, backendId, false);
      target.flush();
    }
  }

  /**
   * Whether the client's own "player loaded" is being waited for.
   *
   * @return true if {@link #loaded} is to be called once that packet has been written
   */
  public boolean awaitsLoaded() {
    return replay == Replay.AWAITING_LOADED;
  }

  /**
   * Called once the client's own "player loaded" has been written to the server.
   *
   * @param target    the connection to the server
   * @param ids       the packet ids of the connection's version
   * @param backendId the entity id the server knows the player by
   */
  public void loaded(MinecraftConnection target, SeamlessPacketIds.Table ids, int backendId) {
    if (replay == Replay.AWAITING_LOADED) {
      hotSwapped(target, ids, backendId, true);
    }
  }

  /**
   * Called once a packet that {@link #observeServerbound} asked about has been written to the
   * server: the target now knows where the gliding client is.
   *
   * @param target    the connection to the server
   * @param client    the connection to the client
   * @param ids       the packet ids of the connection's version
   * @param backendId the entity id the server knows the player by
   * @param clientId  the entity id the client knows itself by
   */
  public void forwarded(MinecraftConnection target, MinecraftConnection client,
      SeamlessPacketIds.Table ids, int backendId, int clientId) {
    if (replay != Replay.AWAITING_MOVE) {
      return;
    }
    replay = Replay.NONE;
    if (gliding && onGround) {
      // Landed in the meantime. Only a server ends a glide, and this one never knew of it.
      gliding = false;
      final ByteBuf data = Unpooled.buffer();
      ProtocolUtils.writeVarInt(data, ids.clientbound().setEntityData());
      ProtocolUtils.writeVarInt(data, clientId);
      client.write(data.writeByte(0).writeByte(0).writeByte(flags()).writeByte(0xFF));
    }
    tell(target, ids, backendId, gliding);
    target.flush();
  }

  private void tell(MinecraftConnection target, SeamlessPacketIds.Table ids, int backendId,
      boolean glide) {
    final SeamlessPacketIds.Serverbound packets = ids.serverbound();
    if (glide) {
      target.delayedWrite(command(ids, backendId, ids.playerCommand(START_FALL_FLYING)));
    }
    if (packets.playerInput() >= 0 && keys != 0) {
      final ByteBuf input = Unpooled.buffer();
      ProtocolUtils.writeVarInt(input, packets.playerInput());
      target.delayedWrite(input.writeByte(keys));
    }
    if (shiftCommand) {
      target.delayedWrite(command(ids, backendId, PRESS_SHIFT_KEY));
    }
    if (sprinting) {
      target.delayedWrite(command(ids, backendId, ids.playerCommand(START_SPRINTING)));
    }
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
