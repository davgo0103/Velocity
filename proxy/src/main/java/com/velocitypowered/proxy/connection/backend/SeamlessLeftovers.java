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
import com.velocitypowered.proxy.protocol.packet.JoinGamePacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Remembers what a server has put on the client that only an explicit packet takes away again:
 * locator bar waypoints, scoreboard objectives, an open container, a camera on another entity,
 * chat completions. A regular switch rebuilds the client's connection state and with it all of
 * these; a hot-swap does not, so the previous server's would stay, and an objective the next
 * server creates under the same name would even disconnect the client.
 *
 * <p>Only what was actually written to the client is noted, and scoreboard teams are left alone:
 * creating an existing team is harmless, and proxy-side scoreboard plugins manage their own.</p>
 *
 * <p>Not thread-safe: used on the player's event loop only.</p>
 */
public final class SeamlessLeftovers {

  private static final int MAX_OBJECTIVES = 1024;
  private static final int OBJECTIVE_ADD = 0;
  private static final int OBJECTIVE_REMOVE = 1;
  private static final int COMPLETIONS_SET = 2;

  private final SeamlessWaypoints waypoints = new SeamlessWaypoints();
  private final Set<String> objectives = new LinkedHashSet<>();
  private boolean containerOpen;
  private boolean cameraElsewhere;
  private boolean completions;
  private boolean dead;

  /**
   * Notes what a raw packet on its way to the client leaves there.
   *
   * @param buf      the raw packet as the client gets it; left untouched
   * @param packetId its packet id
   * @param ids      the packet ids of the connection's version
   * @param clientId the entity id the client knows itself by
   */
  void observeClientbound(ByteBuf buf, int packetId, SeamlessPacketIds.Table ids, int clientId) {
    final SeamlessPacketIds.Clientbound more = ids.clientbound();
    if (packetId < 0) {
      return;
    }
    if (packetId == ids.waypoint()) {
      waypoints.observe(buf, ids);
    } else if (packetId == more.setObjective()) {
      try {
        final ByteBuf in = buf.duplicate();
        ProtocolUtils.readVarInt(in); // packet id
        final String name = ProtocolUtils.readString(in);
        final int mode = in.readByte();
        if (mode == OBJECTIVE_REMOVE) {
          objectives.remove(name);
        } else if (mode == OBJECTIVE_ADD && objectives.size() < MAX_OBJECTIVES) {
          objectives.add(name);
        }
      } catch (RuntimeException e) {
        // Malformed: ignore, tracking is best-effort.
      }
    } else if (packetId == more.openScreen() || packetId == more.mountScreenOpen()) {
      containerOpen = true;
    } else if (packetId == more.containerClose()) {
      containerOpen = false;
    } else if (packetId == more.setCamera()) {
      try {
        final ByteBuf in = buf.duplicate();
        ProtocolUtils.readVarInt(in); // packet id
        cameraElsewhere = ProtocolUtils.readVarInt(in) != clientId;
      } catch (RuntimeException e) {
        // Malformed: ignore.
      }
    } else if (packetId == more.customChatCompletions()) {
      completions = true;
    } else if (packetId == more.playerCombatKill()) {
      try {
        final ByteBuf in = buf.duplicate();
        ProtocolUtils.readVarInt(in); // packet id
        dead |= ProtocolUtils.readVarInt(in) == clientId;
      } catch (RuntimeException e) {
        // Malformed: ignore.
      }
    } else if (packetId == ids.respawn()) {
      // A new player object: alive, and the client has closed its container.
      dead = false;
      containerOpen = false;
    }
  }

  /**
   * Whether the player has died on this server and not respawned: the client shows the death
   * screen, which only a Respawn takes away.
   *
   * @return true if the client's player is dead
   */
  public boolean isOwnPlayerDead() {
    return dead;
  }

  /**
   * Notes a raw packet from the client that ends something the server started: the client says
   * so when the player closes a container.
   *
   * @param buf the raw packet; left untouched
   * @param ids the packet ids of the connection's version
   */
  public void observeServerbound(ByteBuf buf, SeamlessPacketIds.Table ids) {
    if (SeamlessPacketIds.peekVarInt(buf) == ids.serverbound().containerClose()) {
      containerOpen = false;
    }
  }

  /** Forgets everything: the client has rebuilt its connection state (configuration, JoinGame). */
  void reset() {
    waypoints.forgetAll();
    objectives.clear();
    containerOpen = false;
    cameraElsewhere = false;
    completions = false;
    dead = false;
  }

  /**
   * Forgets everything and returns the packets that take it off the client.
   *
   * @param ids      the packet ids of the connection's version
   * @param clientId the entity id the client knows itself by
   * @return raw packets, owned by the caller
   */
  public List<ByteBuf> removeAll(SeamlessPacketIds.Table ids, int clientId) {
    final SeamlessPacketIds.Clientbound more = ids.clientbound();
    final List<ByteBuf> packets = new ArrayList<>(waypoints.removeAll(ids));
    for (String objective : objectives) {
      final ByteBuf out = packet(more.setObjective());
      ProtocolUtils.writeString(out, objective);
      packets.add(out.writeByte(OBJECTIVE_REMOVE));
    }
    if (containerOpen) {
      // The client does not look at the container id; it closes whatever screen it shows, which
      // is why this is only sent when the server has one open.
      packets.add(packet(more.containerClose()).writeByte(0));
    }
    if (cameraElsewhere) {
      final ByteBuf out = packet(more.setCamera());
      ProtocolUtils.writeVarInt(out, clientId);
      packets.add(out);
    }
    if (completions) {
      final ByteBuf out = packet(more.customChatCompletions());
      ProtocolUtils.writeVarInt(out, COMPLETIONS_SET);
      ProtocolUtils.writeVarInt(out, 0); // no entries
      packets.add(out);
    }
    reset();
    return packets;
  }

  /**
   * Builds the packets that put a hot-swapped client where a client that has just joined the
   * target would be, as far as that takes no state of the previous server to know. They must
   * reach the client before the target's own packets.
   *
   * <p>A server sends a player its own entity data only when it changes. Whatever the previous
   * server had set and the target has not (burning, glowing, a bed, absorption, stuck arrows)
   * would stay for good, so the entries are put back to what a new player has; the target's
   * values follow in its join sequence. The JoinGame the client never sees also carries a few
   * game rules, which have play packets of their own.</p>
   *
   * @param ids      the packet ids of the connection's version
   * @param clientId the entity id the client knows itself by
   * @param flags    the shared flags to keep: what the client does itself and the target is
   *                 told of (see {@link SeamlessInput#flags()})
   * @param joinGame the target's JoinGame
   * @param respawned whether the client has just been sent a Respawn, which gives it a new
   *                 player object with new entity data
   * @return raw packets, owned by the caller
   */
  public static List<ByteBuf> freshStart(SeamlessPacketIds.Table ids, int clientId, int flags,
      JoinGamePacket joinGame, boolean respawned) {
    final SeamlessPacketIds.Clientbound more = ids.clientbound();
    final List<ByteBuf> packets = new ArrayList<>();
    if (more.clearDialog() >= 0) {
      packets.add(packet(more.clearDialog())); // does nothing unless a dialog is shown
    }
    if (!respawned) {
      packets.add(ownEntityData(ids, clientId, flags));
    }
    packets.add(SeamlessPacketIds.gameEvent(ids, 11, joinGame.getShowRespawnScreen() ? 0f : 1f,
        Unpooled.buffer())); // immediate respawn
    packets.add(SeamlessPacketIds.gameEvent(ids, 12, joinGame.getDoLimitedCrafting() ? 1f : 0f,
        Unpooled.buffer()));
    packets.add(packet(ids.entityEvent()).writeInt(clientId)
        .writeByte(joinGame.isReducedDebugInfo() ? 22 : 23));
    return packets;
  }

  /**
   * The entity data of a new player, as far as the layout is known for the version: a wrong
   * serializer or index disconnects the client. Health is left out (the target always sends
   * it), and so is the pose, which the client works out itself.
   */
  private static ByteBuf ownEntityData(SeamlessPacketIds.Table ids, int clientId, int flags) {
    final ProtocolVersion version = ids.version();
    // The player's own entries were renumbered in 1.21.9. Nothing beyond the entries of every
    // living entity is written for a version newer than the last one checked against a client.
    final boolean old = version.lessThan(ProtocolVersion.MINECRAFT_1_21_9);
    final boolean checked = version.noGreaterThan(ProtocolVersion.MINECRAFT_26_3);
    final ByteBuf data = packet(ids.clientbound().setEntityData());
    ProtocolUtils.writeVarInt(data, clientId);
    // index, serializer, value
    data.writeByte(0).writeByte(0).writeByte(flags); // shared flags
    data.writeByte(1).writeByte(1);
    ProtocolUtils.writeVarInt(data, 300); // air
    data.writeByte(4).writeByte(8).writeByte(0); // silent
    data.writeByte(5).writeByte(8).writeByte(0); // no gravity
    data.writeByte(7).writeByte(1).writeByte(0); // ticks frozen
    data.writeByte(8).writeByte(0).writeByte(0); // using an item, riptide
    // effects: a colour until 1.20.5, since then a list of particles
    data.writeByte(10).writeByte(version.lessThan(ProtocolVersion.MINECRAFT_1_20_5) ? 1
        : old ? 18 : 17).writeByte(0);
    data.writeByte(11).writeByte(8).writeByte(0); // ambient effect
    data.writeByte(12).writeByte(1).writeByte(0); // arrows
    data.writeByte(13).writeByte(1).writeByte(0); // stingers
    data.writeByte(14).writeByte(11).writeByte(0); // sleeping position: none
    if (checked) {
      data.writeByte(old ? 15 : 17).writeByte(3).writeFloat(0f); // absorption
    }
    final SeamlessPacketIds.Entities entities = ids.entities();
    if (checked && !old && entities != null) {
      // parrots on the shoulders; NBT before 1.21.9, which is left alone
      data.writeByte(19).writeByte(entities.optionalIntSerializer()).writeByte(0);
      data.writeByte(20).writeByte(entities.optionalIntSerializer()).writeByte(0);
    }
    return data.writeByte(0xFF);
  }

  private static ByteBuf packet(int packetId) {
    final ByteBuf out = Unpooled.buffer();
    ProtocolUtils.writeVarInt(out, packetId);
    return out;
  }
}
