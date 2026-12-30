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
import com.velocitypowered.proxy.protocol.packet.JoinGamePacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.util.List;
import org.junit.jupiter.api.Test;

class SeamlessLeftoversTest {

  private static final int CLIENT_ID = 300;

  private final SeamlessPacketIds.Table ids =
      SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_26_2);
  private final SeamlessLeftovers leftovers = new SeamlessLeftovers();

  private static ByteBuf packet(int id, int... body) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeVarInt(buf, id);
    for (int b : body) {
      buf.writeByte(b);
    }
    return buf;
  }

  private void fromServer(ByteBuf buf) {
    final int before = buf.readerIndex();
    leftovers.observeClientbound(buf, SeamlessPacketIds.peekVarInt(buf), ids, CLIENT_ID);
    assertEquals(before, buf.readerIndex());
  }

  private void objective(String name, int mode) {
    final ByteBuf buf = packet(0x6A);
    ProtocolUtils.writeString(buf, name);
    fromServer(buf.writeByte(mode).writeBytes(new byte[] {10, 0, 0})); // the rest is not read
  }

  private List<String> removed() {
    return leftovers.removeAll(ids, CLIENT_ID).stream().map(ByteBufUtil::hexDump).toList();
  }

  private static String hex(ByteBuf buf) {
    return ByteBufUtil.hexDump(buf);
  }

  @Test
  void removesTheObjectivesThatAreStillThere() {
    objective("health", 0);
    objective("kills", 0);
    objective("health", 2); // an update
    objective("kills", 1); // removed by the server itself
    objective("sidebar", 0);

    final ByteBuf health = packet(0x6A);
    ProtocolUtils.writeString(health, "health");
    final ByteBuf sidebar = packet(0x6A);
    ProtocolUtils.writeString(sidebar, "sidebar");
    assertEquals(List.of(hex(health.writeByte(1)), hex(sidebar.writeByte(1))), removed());
    assertTrue(removed().isEmpty());
  }

  @Test
  void closesContainersOnlyWhileOneIsOpen() {
    fromServer(packet(0x3B, 5, 2, 0)); // open screen
    assertEquals(List.of("1100"), removed());

    fromServer(packet(0x3B, 5, 2, 0));
    fromServer(packet(0x11, 5)); // closed by the server
    assertTrue(removed().isEmpty());

    fromServer(packet(0x29, 6, 3, 0, 0, 0, 9)); // mount screen
    leftovers.observeServerbound(packet(0x13, 6), ids); // closed by the player
    assertTrue(removed().isEmpty());

    fromServer(packet(0x3B, 5, 2, 0));
    leftovers.observeServerbound(packet(0x2A, 0, 1, 0), ids); // something else from the player
    assertEquals(List.of("1100"), removed());
  }

  @Test
  void bringsTheCameraBack() {
    final ByteBuf elsewhere = packet(0x5D);
    ProtocolUtils.writeVarInt(elsewhere, 42);
    fromServer(elsewhere);
    final ByteBuf self = packet(0x5D);
    ProtocolUtils.writeVarInt(self, CLIENT_ID);
    assertEquals(List.of(hex(self)), removed());

    fromServer(elsewhere);
    fromServer(self); // the server gave it back itself
    assertTrue(removed().isEmpty());
  }

  @Test
  void clearsChatCompletionsOnlyIfThereWereAny() {
    assertTrue(removed().isEmpty());
    fromServer(packet(0x17, 0, 1, 2, 'h', 'i'));
    assertEquals(List.of("170200"), removed());
  }

  @Test
  void newConnectionStateLeavesNothingBehind() {
    objective("health", 0);
    fromServer(packet(0x3B, 5, 2, 0));
    fromServer(packet(0x17, 0, 0));
    leftovers.reset();
    assertTrue(removed().isEmpty());
  }

  @Test
  void knowsWhetherThePlayerIsDead() {
    final ByteBuf someoneElse = packet(0x44);
    ProtocolUtils.writeVarInt(someoneElse, 42);
    fromServer(someoneElse.writeByte(0));
    assertFalse(leftovers.isOwnPlayerDead());
    final ByteBuf self = packet(0x44);
    ProtocolUtils.writeVarInt(self, CLIENT_ID);
    fromServer(self.writeByte(0));
    assertTrue(leftovers.isOwnPlayerDead());
    fromServer(packet(0x52, 1, 2, 3)); // respawn
    assertFalse(leftovers.isOwnPlayerDead());
  }

  @Test
  void freshStartIsWhatNewPlayersHave() {
    final JoinGamePacket joinGame = new JoinGamePacket();
    joinGame.setDoLimitedCrafting(true);
    joinGame.setReducedDebugInfo(false);
    final List<String> packets = SeamlessLeftovers.freshStart(ids, CLIENT_ID, 0x0A, joinGame,
        false).stream().map(ByteBufUtil::hexDump).toList();
    assertEquals(List.of(
        "8b01", // clear dialog
        "63ac02" // the player's own entity data
            + "00000a" + "0101ac02" + "040800" + "050800" + "070100" + "080000" + "0a1100"
            + "0b0800" + "0c0100" + "0d0100" + "0e0b00" + "110300000000" + "131300" + "141300"
            + "ff",
        "260b3f800000", // respawn at once (the packet's flag says: no respawn screen)
        "260c3f800000", // limited crafting
        "220000012c17"), // full debug info
        packets);
    // a Respawn has given the client a new player already
    assertEquals(4, SeamlessLeftovers.freshStart(ids, CLIENT_ID, 0, joinGame, true).size());
  }

  private static String ownData(ProtocolVersion version) {
    return hex(SeamlessLeftovers.freshStart(SeamlessPacketIds.forVersion(version), 5, 0,
        new JoinGamePacket(), false).stream()
        .filter(buf -> buf.readableBytes() > 12).findFirst().orElseThrow());
  }

  /** A wrong index or serializer here disconnects the client, so every layout is spelled out. */
  @Test
  void olderPlayersKeepTheirOwnEntries() {
    final String common = "000000" + "0101ac02" + "040800" + "050800" + "070100" + "080000";
    final String living = "0b0800" + "0c0100" + "0d0100" + "0e0b00";
    // effects are a colour, absorption is entry 15, parrots are NBT (left alone)
    assertEquals("5405" + common + "0a0100" + living + "0f0300000000" + "ff",
        ownData(ProtocolVersion.MINECRAFT_1_20_2));
    // effects are a list of particles, serializer 18
    assertEquals("5d05" + common + "0a1200" + living + "0f0300000000" + "ff",
        ownData(ProtocolVersion.MINECRAFT_1_21_4));
    assertEquals("5c05" + common + "0a1200" + living + "0f0300000000" + "ff",
        ownData(ProtocolVersion.MINECRAFT_1_21_7));
    // 1.21.9 renumbered the player's own entries
    assertEquals("6105" + common + "0a1100" + living + "110300000000" + "131300" + "141300"
        + "ff", ownData(ProtocolVersion.MINECRAFT_1_21_9));
    assertEquals("6505" + common + "0a1100" + living + "110300000000" + "131300" + "141300"
        + "ff", ownData(ProtocolVersion.MINECRAFT_26_3));
    // not checked against a client yet: only what every living entity has
    assertEquals("6605" + common + "0a1100" + living + "ff",
        ownData(ProtocolVersion.MINECRAFT_26_4));
  }
}
