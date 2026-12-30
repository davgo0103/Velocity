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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.connection.registry.DimensionInfo;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.packet.JoinGamePacket;
import com.velocitypowered.proxy.protocol.packet.RespawnPacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import org.junit.jupiter.api.Test;

class SeamlessWorldTest {

  private static final SeamlessWorld OVERWORLD = new SeamlessWorld("minecraft:overworld", "0");
  private static final SeamlessWorld END = new SeamlessWorld("minecraft:the_end", "1");
  private static final SeamlessWorld NETHER = new SeamlessWorld("minecraft:the_nether", "2");
  private static final SeamlessWorld DEEP = new SeamlessWorld("space:deep", "3");
  private static final SeamlessWorld MOON = new SeamlessWorld("space:moon", "4");
  private static final SeamlessWorld CAVE = new SeamlessWorld("space:cave", "5");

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

  /** The registries of a client: vanilla types from its own pack, the planets with their data. */
  private static RegistryFingerprint.Result registries() {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeString(buf, "minecraft:dimension_type");
    ProtocolUtils.writeVarInt(buf, 8);
    for (String vanilla : new String[] {"minecraft:overworld", "minecraft:the_end",
        "minecraft:the_nether"}) {
      ProtocolUtils.writeString(buf, vanilla);
      buf.writeBoolean(false);
    }
    planet(buf, "space:deep", -128, 384, true);
    planet(buf, "space:moon", -64, 384, true);
    planet(buf, "space:cave", -64, 384, false);
    for (String unknown : new String[] {"mod:one", "mod:two"}) { // from a pack of a mod
      ProtocolUtils.writeString(buf, unknown);
      buf.writeBoolean(false);
    }
    final RegistryFingerprint fingerprint = new RegistryFingerprint();
    fingerprint.addRegistry(buf, ProtocolVersion.MINECRAFT_26_2);
    return fingerprint.finish();
  }

  private static void planet(ByteBuf buf, String id, int minY, int height, boolean sky) {
    ProtocolUtils.writeString(buf, id);
    buf.writeBoolean(true);
    ProtocolUtils.writeBinaryTag(buf, ProtocolVersion.MINECRAFT_26_2, CompoundBinaryTag.builder()
        .putInt("min_y", minY).putInt("height", height).putBoolean("has_skylight", sky).build());
  }

  @Test
  void anotherWorldOfTheSameShapeNeedsNoReload() {
    final RegistryFingerprint.Result registries = registries();
    assertFalse(SeamlessWorld.needsReload(OVERWORLD, MOON, false, false, registries));
    assertFalse(SeamlessWorld.needsReload(MOON, OVERWORLD, false, false, registries));
    assertFalse(SeamlessWorld.needsReload(MOON, MOON, false, false, registries));
    // two worlds of one type are alike even where the type's shape is unknown
    assertFalse(SeamlessWorld.needsReload(new SeamlessWorld("a", "9"),
        new SeamlessWorld("b", "9"), false, false, registries));
  }

  @Test
  void worldTheLevelCannotHoldReloads() {
    final RegistryFingerprint.Result registries = registries();
    assertTrue(SeamlessWorld.needsReload(OVERWORLD, NETHER, false, false, registries), "height");
    assertTrue(SeamlessWorld.needsReload(MOON, DEEP, false, false, registries), "depth");
    assertTrue(SeamlessWorld.needsReload(MOON, CAVE, false, false, registries), "sky light");
    assertTrue(SeamlessWorld.needsReload(NETHER, END, false, false, registries), "the end");
    assertTrue(SeamlessWorld.needsReload(MOON, new SeamlessWorld("b", "9"), false, false,
        registries), "a type the registries do not hold");
  }

  @Test
  void whatIsUnknownReloads() {
    final RegistryFingerprint.Result registries = registries();
    assertTrue(SeamlessWorld.needsReload(null, MOON, false, false, registries));
    assertTrue(SeamlessWorld.needsReload(MOON, null, false, false, registries));
    assertTrue(SeamlessWorld.needsReload(OVERWORLD, MOON, false, false, null));
    assertTrue(SeamlessWorld.needsReload(new SeamlessWorld("a", "6"),
        new SeamlessWorld("b", "7"), false, false, registries), "two types of unknown shape");
    // before 1.20.5 a type is a name
    assertTrue(SeamlessWorld.needsReload(new SeamlessWorld("a", "minecraft:overworld"),
        new SeamlessWorld("b", "minecraft:overworld_caves"), false, false, registries));
  }

  @Test
  void theDeadReloadAndSoDoesEveryChangeIfAsked() {
    final RegistryFingerprint.Result registries = registries();
    assertTrue(SeamlessWorld.needsReload(MOON, MOON, true, false, registries));
    assertTrue(SeamlessWorld.needsReload(OVERWORLD, MOON, false, true, registries));
    assertFalse(SeamlessWorld.needsReload(MOON, MOON, false, true, registries));
  }

  @Test
  void unreadableMeansUnknown() {
    assertNull(SeamlessWorld.ofRespawn(Unpooled.buffer().writeByte(0x52),
        ProtocolVersion.MINECRAFT_26_2));
    assertNull(SeamlessWorld.of(new JoinGamePacket(), ProtocolVersion.MINECRAFT_26_2));
  }
}
