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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SeamlessWaypointsTest {

  private static final int TRACK = 0;
  private static final int UNTRACK = 1;
  private static final int UPDATE = 2;

  private final SeamlessPacketIds.Table ids =
      SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_26_2);
  private final SeamlessWaypoints waypoints = new SeamlessWaypoints();

  private void send(int operation, Object waypoint) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeVarInt(buf, ids.waypoint());
    ProtocolUtils.writeVarInt(buf, operation);
    buf.writeBoolean(waypoint instanceof UUID);
    if (waypoint instanceof UUID uuid) {
      ProtocolUtils.writeUuid(buf, uuid);
    } else {
      ProtocolUtils.writeString(buf, (String) waypoint);
    }
    ProtocolUtils.writeString(buf, "minecraft:default");
    buf.writeBoolean(true).writeMedium(0x00FF00);
    ProtocolUtils.writeVarInt(buf, 3);
    buf.writeFloat(1f);
    final int before = buf.readerIndex();
    waypoints.observe(buf, ids);
    assertEquals(before, buf.readerIndex());
  }

  private List<Object> removed() {
    final List<Object> removed = new ArrayList<>();
    for (ByteBuf buf : waypoints.removeAll(ids)) {
      assertEquals(ids.waypoint(), ProtocolUtils.readVarInt(buf));
      assertEquals(UNTRACK, ProtocolUtils.readVarInt(buf));
      removed.add(buf.readBoolean() ? ProtocolUtils.readUuid(buf) : ProtocolUtils.readString(buf));
      assertEquals("minecraft:default", ProtocolUtils.readString(buf));
      assertFalse(buf.readBoolean());
      assertEquals(0, ProtocolUtils.readVarInt(buf));
      assertFalse(buf.isReadable());
    }
    return removed;
  }

  @Test
  void removesWhatIsStillShown() {
    final UUID stays = UUID.randomUUID();
    final UUID gone = UUID.randomUUID();
    send(TRACK, stays);
    send(TRACK, gone);
    send(TRACK, "named");
    send(UPDATE, stays);
    send(TRACK, stays);
    send(UNTRACK, gone);

    assertEquals(List.of(stays, "named"), removed());
    assertTrue(removed().isEmpty());
  }

  @Test
  void ignoresOtherPacketsAndOlderVersions() {
    final ByteBuf other = Unpooled.buffer();
    ProtocolUtils.writeVarInt(other, ids.waypoint() + 1);
    ProtocolUtils.writeVarInt(other, TRACK);
    other.writeBoolean(true);
    ProtocolUtils.writeUuid(other, UUID.randomUUID());
    waypoints.observe(other, ids);

    final SeamlessPacketIds.Table old =
        SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_5);
    assertEquals(-1, old.waypoint());
    waypoints.observe(other, old);

    assertTrue(removed().isEmpty());
  }
}
