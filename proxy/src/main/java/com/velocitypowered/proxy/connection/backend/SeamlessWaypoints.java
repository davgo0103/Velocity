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

import com.velocitypowered.proxy.protocol.ProtocolUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Remembers which locator bar waypoints (1.21.6+) a server has put on the client. They belong to
 * the client's connection, not to its world, and only an explicit packet takes one away, so after
 * a hot-swap those of the previous server would stay on the bar for good.
 *
 * <p>Not thread-safe: used on the player's event loop only.</p>
 */
public final class SeamlessWaypoints {

  private static final int MAX_TRACKED = 65536;
  private static final int TRACK = 0;
  private static final int UNTRACK = 1;
  private static final int TYPE_EMPTY = 0;

  /** The waypoints on the client, each a {@link UUID} or a {@link String}. */
  private final Set<Object> shown = new LinkedHashSet<>();

  /**
   * Notes the waypoint that a raw clientbound packet adds or removes, if it is such a packet.
   *
   * @param buf the raw packet; left untouched
   * @param ids the packet ids of the connection's version
   */
  void observe(ByteBuf buf, SeamlessPacketIds.Table ids) {
    if (ids.waypoint() < 0 || SeamlessPacketIds.peekVarInt(buf) != ids.waypoint()) {
      return;
    }
    try {
      final ByteBuf in = buf.duplicate();
      ProtocolUtils.readVarInt(in); // packet id
      final int operation = ProtocolUtils.readVarInt(in);
      if (operation != TRACK && operation != UNTRACK) {
        return;
      }
      final Object waypoint = in.readBoolean() ? ProtocolUtils.readUuid(in)
          : ProtocolUtils.readString(in);
      if (operation == UNTRACK) {
        shown.remove(waypoint);
      } else if (shown.size() < MAX_TRACKED) {
        shown.add(waypoint);
      }
    } catch (RuntimeException e) {
      // Malformed: ignore, tracking is best-effort.
    }
  }

  /** Forgets every waypoint: the client has rebuilt its connection state. */
  void forgetAll() {
    shown.clear();
  }

  /**
   * Forgets every waypoint and returns the packets that take them off the client.
   *
   * @param ids the packet ids of the connection's version
   * @return one raw packet per waypoint, owned by the caller
   */
  public List<ByteBuf> removeAll(SeamlessPacketIds.Table ids) {
    final List<ByteBuf> packets = new ArrayList<>(shown.size());
    for (Object waypoint : shown) {
      final ByteBuf out = Unpooled.buffer();
      ProtocolUtils.writeVarInt(out, ids.waypoint());
      ProtocolUtils.writeVarInt(out, UNTRACK);
      out.writeBoolean(waypoint instanceof UUID);
      if (waypoint instanceof UUID uuid) {
        ProtocolUtils.writeUuid(out, uuid);
      } else {
        ProtocolUtils.writeString(out, (String) waypoint);
      }
      // The client reads a whole waypoint, but only its id matters here.
      ProtocolUtils.writeString(out, "minecraft:default"); // icon style
      out.writeBoolean(false); // no icon colour
      ProtocolUtils.writeVarInt(out, TYPE_EMPTY);
      packets.add(out);
    }
    shown.clear();
    return packets;
  }
}
