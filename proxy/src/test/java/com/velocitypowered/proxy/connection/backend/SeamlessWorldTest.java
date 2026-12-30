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
import static org.junit.jupiter.api.Assertions.assertNull;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.connection.registry.DimensionInfo;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.packet.JoinGamePacket;
import com.velocitypowered.proxy.protocol.packet.RespawnPacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

class SeamlessWorldTest {

  private static JoinGamePacket joinGame(ProtocolVersion version, int type, String typeName,
      String world) {
    final JoinGamePacket joinGame = new JoinGamePacket();
    joinGame.setDimension(type);
    joinGame.setDimensionInfo(new DimensionInfo(typeName, world, false, false, version));
    return joinGame;
  }

  /** A Respawn as a backend sends it: the one the proxy itself builds from a JoinGame. */
  private static ByteBuf respawn(ProtocolVersion version, JoinGamePacket joinGame) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeVarInt(buf, 0x52);
    RespawnPacket.fromJoinGame(joinGame).encode(buf, ProtocolUtils.Direction.CLIENTBOUND, version);
    return buf;
  }

  @Test
  void readsTheWorldOfJoinGameAndRespawnAlike() {
    for (ProtocolVersion version : new ProtocolVersion[] {ProtocolVersion.MINECRAFT_1_20_2,
        ProtocolVersion.MINECRAFT_1_21_4, ProtocolVersion.MINECRAFT_26_2,
        ProtocolVersion.MINECRAFT_26_4_1}) {
      final JoinGamePacket joinGame = joinGame(version, 7, "space:moon_type", "space:moon");
      final SeamlessWorld world = SeamlessWorld.of(joinGame, version);
      assertEquals("space:moon", world.key(), version.toString());
      // a registry id since 1.20.5, a name before
      assertEquals(version.noLessThan(ProtocolVersion.MINECRAFT_1_20_5) ? "7" : "space:moon_type",
          world.type(), version.toString());
      final ByteBuf respawn = respawn(version, joinGame);
      assertEquals(world, SeamlessWorld.ofRespawn(respawn, version), version.toString());
      assertEquals(0, respawn.readerIndex());
    }
  }

  @Test
  void unreadableMeansUnknown() {
    assertNull(SeamlessWorld.ofRespawn(Unpooled.buffer().writeByte(0x52),
        ProtocolVersion.MINECRAFT_26_2));
    assertNull(SeamlessWorld.of(new JoinGamePacket(), ProtocolVersion.MINECRAFT_26_2));
  }
}
