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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SeamlessPacketIdsTest {

  /**
   * Fails when Velocity gains a Minecraft version that the seamless packet table does not cover.
   * Regenerate the table with scripts/seamless-packet-ids.py (see SEAMLESS.md); until then such
   * players would silently fall back to the regular switch.
   */
  @Test
  void everySupportedVersionHasPacketIds() {
    for (ProtocolVersion version : ProtocolVersion.values()) {
      if (version.noLessThan(ProtocolVersion.MINECRAFT_1_20_2)) {
        assertTrue(SeamlessPacketIds.isSupported(version),
            "SeamlessPacketIds has no table for " + version
                + " — regenerate it with scripts/seamless-packet-ids.py");
      }
    }
  }

  @Test
  void tableMatchesKnownIds() {
    // Spot checks against values verified on real clients before the table was generated.
    final SeamlessPacketIds.Table v1212 = SeamlessPacketIds.forVersion(
        ProtocolVersion.MINECRAFT_1_21_2);
    assertNotNull(v1212);
    assertEquals(0x47, v1212.removeEntities());
    assertEquals(0x0C, v1212.chunkBatchFinished());
    assertEquals(0x4C, v1212.respawn());

    final SeamlessPacketIds.Table v263 = SeamlessPacketIds.forVersion(
        ProtocolVersion.MINECRAFT_26_3);
    assertNotNull(v263);
    assertEquals(0x4E, v263.removeEntities());
    assertEquals(0x0B, v263.chunkBatchFinished());
    assertEquals(0x54, v263.respawn());
    assertEquals(SeamlessPacketIds.LAYOUT_LEADING_INT, v263.clientboundLayout(0x22)); // event
    assertEquals(SeamlessPacketIds.LAYOUT_VARINT_LIST, v263.clientboundLayout(0x4E));
    assertEquals(SeamlessPacketIds.LAYOUT_LEADING_VARINT, v263.serverboundLayout(0x1A)); // use
    assertEquals(SeamlessPacketIds.LAYOUT_ENTITY_SOUND, v263.clientboundLayout(0x76));

    // 26.4 sends knockback as a packet of its own, near the start of the list.
    for (ProtocolVersion version : new ProtocolVersion[] {
        ProtocolVersion.MINECRAFT_26_4, ProtocolVersion.MINECRAFT_26_4_1}) {
      final SeamlessPacketIds.Table v264 = SeamlessPacketIds.forVersion(version);
      assertNotNull(v264);
      assertEquals(0x4F, v264.removeEntities());
      assertEquals(0x0C, v264.chunkBatchFinished());
      assertEquals(0x28, v264.gameEvent());
      assertEquals(0x55, v264.respawn());
      assertEquals(SeamlessPacketIds.LAYOUT_LEADING_VARINT, v264.clientboundLayout(0x02));
      assertEquals(SeamlessPacketIds.LAYOUT_LEADING_INT, v264.clientboundLayout(0x23)); // event
      assertEquals(SeamlessPacketIds.LAYOUT_ENTITY_SOUND, v264.clientboundLayout(0x77));
    }
  }

  /** An id that is wrong in either mapping would take another entity packet's place. */
  @Test
  void entitySoundHasAnIdOfItsOwn() {
    for (ProtocolVersion version : ProtocolVersion.values()) {
      final SeamlessPacketIds.Table table = SeamlessPacketIds.forVersion(version);
      if (table == null) {
        continue;
      }
      int sounds = 0;
      int others = 0;
      for (int id = 0; id < 256; id++) {
        final byte layout = table.clientboundLayout(id);
        sounds += layout == SeamlessPacketIds.LAYOUT_ENTITY_SOUND ? 1 : 0;
        others += layout > SeamlessPacketIds.LAYOUT_LEADING_VARINT
            && layout != SeamlessPacketIds.LAYOUT_ENTITY_SOUND ? 1 : 0;
      }
      assertEquals(1, sounds, version.toString());
      // event, link, take item, passengers, remove; and add entity and its data
      assertEquals(7, others, version.toString());
    }
  }

  /**
   * Entity types and serializers are kept by hand and move in nearly every release. A version
   * without them would quietly lose the rewrites of the ids inside entity packets.
   */
  @Test
  void everySupportedVersionKnowsItsEntities() {
    for (ProtocolVersion version : ProtocolVersion.values()) {
      final SeamlessPacketIds.Table table = SeamlessPacketIds.forVersion(version);
      if (table == null) {
        continue;
      }
      final SeamlessPacketIds.Entities entities = table.entities();
      assertNotNull(entities, "SeamlessPacketIds has no entities() line for " + version);
      assertEquals(SeamlessPacketIds.LAYOUT_ADD_ENTITY,
          table.clientboundLayout(table.addEntity()), version.toString());
      assertEquals(SeamlessPacketIds.LAYOUT_ENTITY_DATA,
          table.clientboundLayout(table.clientbound().setEntityData()), version.toString());
      // 20 from 1.20.5 until the NBT serializer ahead of it went away in 1.21.9
      assertEquals(version.noLessThan(ProtocolVersion.MINECRAFT_1_20_5)
          && version.lessThan(ProtocolVersion.MINECRAFT_1_21_9) ? 20 : 19,
          entities.optionalIntSerializer(), version.toString());
    }
  }

  /** Values read from the 26.2 client and, for the old ones, from two other sources. */
  @Test
  void morePacketsMatchKnownIds() {
    final SeamlessPacketIds.Table v262 = SeamlessPacketIds.forVersion(
        ProtocolVersion.MINECRAFT_26_2);
    assertNotNull(v262);
    assertEquals(new SeamlessPacketIds.Clientbound(0x63, 0x6A, 0x3B, 0x29, 0x11, 0x8B, 0x17,
        0x5D, 0x44), v262.clientbound());
    assertEquals(new SeamlessPacketIds.Serverbound(0x3E, 0x13, 0x2A, 0x2B, 0x2C, 0x00, 0x1E,
        0x21), v262.serverbound());
    assertEquals(new SeamlessPacketIds.Entities(19, 157, 53, 63, 40), v262.entities());
    assertEquals(0x22, v262.entityEvent());
    assertEquals(SeamlessPacketIds.LAYOUT_LEADING_VARINT_PLUS_ONE, v262.serverboundLayout(0x3E));
    assertEquals(SeamlessPacketIds.LAYOUT_LEADING_VARINT, v262.clientboundLayout(0x02)); // swing
    assertEquals(6, v262.playerCommand(6));
    assertFalse(v262.shiftIsCommand());
    assertTrue(v262.addEntityDataLast());

    // 26.1 spectates by a plain id; the packet kept its number and changed its body in 26.2
    assertEquals(SeamlessPacketIds.LAYOUT_LEADING_VARINT, SeamlessPacketIds.forVersion(
        ProtocolVersion.MINECRAFT_26_1).serverboundLayout(0x3E));
    assertEquals(SeamlessPacketIds.LAYOUT_LEADING_VARINT_PLUS_ONE, SeamlessPacketIds.forVersion(
        ProtocolVersion.MINECRAFT_26_3).serverboundLayout(0x3F));

    final SeamlessPacketIds.Table v1202 = SeamlessPacketIds.forVersion(
        ProtocolVersion.MINECRAFT_1_20_2);
    assertNotNull(v1202);
    // no dialogs yet, and what is called Player Input there steers a vehicle
    assertEquals(new SeamlessPacketIds.Clientbound(0x54, 0x5A, 0x31, 0x21, 0x12, -1, 0x17,
        0x4E, 0x3A), v1202.clientbound());
    assertEquals(new SeamlessPacketIds.Serverbound(-1, 0x0E, 0x21, -1, -1, 0x00, 0x16, 0x19),
        v1202.serverbound());
    assertEquals(8, v1202.playerCommand(6)); // the two shift actions come first
    assertTrue(v1202.shiftIsCommand());
    assertFalse(v1202.addEntityDataLast());

    final SeamlessPacketIds.Table v1215 = SeamlessPacketIds.forVersion(
        ProtocolVersion.MINECRAFT_1_21_5);
    assertEquals(0x29, v1215.serverbound().playerInput());
    assertTrue(v1215.shiftIsCommand());
    assertFalse(SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_6).shiftIsCommand());
    assertFalse(SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_7)
        .addEntityDataLast());
    assertTrue(SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_9)
        .addEntityDataLast());
  }

  /** The ids in the clients' own packet lists. */
  @Test
  void waypointMatchesKnownIds() {
    assertEquals(-1, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_5).waypoint());
    assertEquals(0x83, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_6).waypoint());
    assertEquals(0x83, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_7).waypoint());
    assertEquals(0x88, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_9).waypoint());
    assertEquals(0x88, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_11).waypoint());
    assertEquals(0x8A, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_26_1).waypoint());
    assertEquals(0x8A, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_26_2).waypoint());
    assertEquals(0x8D, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_26_3).waypoint());
    assertEquals(0x8E, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_26_4).waypoint());
    assertEquals(0x8E, SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_26_4_1).waypoint());
  }

  @Test
  void recognizesLevelLoadStartEvent() {
    final SeamlessPacketIds.Table ids = SeamlessPacketIds.forVersion(
        ProtocolVersion.MINECRAFT_1_21);
    assertNotNull(ids);
    assertTrue(SeamlessPacketIds.isLevelLoadStartEvent(
        SeamlessPacketIds.gameEvent(ids, 13, 0f, Unpooled.buffer()), ids));
    assertFalse(SeamlessPacketIds.isLevelLoadStartEvent(
        SeamlessPacketIds.gameEvent(ids, 7, 0f, Unpooled.buffer()), ids));
    assertFalse(SeamlessPacketIds.isLevelLoadStartEvent(
        SeamlessPacketIds.gameEvent(ids, 13, 1f, Unpooled.buffer()), ids));
  }

  @Test
  void recognizesSignedPlayerChat() {
    for (ProtocolVersion version : new ProtocolVersion[] {
        ProtocolVersion.MINECRAFT_1_21_4, ProtocolVersion.MINECRAFT_1_21_5}) {
      final SeamlessPacketIds.Table ids = SeamlessPacketIds.forVersion(version);
      assertNotNull(ids);
      assertTrue(SeamlessPacketIds.isSignedPlayerChat(playerChat(ids, version, true), ids,
          version), version.toString());
      assertFalse(SeamlessPacketIds.isSignedPlayerChat(playerChat(ids, version, false), ids,
          version), version.toString());
    }
  }

  private static ByteBuf playerChat(SeamlessPacketIds.Table ids, ProtocolVersion version,
      boolean signed) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeVarInt(buf, ids.playerChat());
    if (version.noLessThan(ProtocolVersion.MINECRAFT_1_21_5)) {
      ProtocolUtils.writeVarInt(buf, 300); // global index (multi-byte on purpose)
    }
    ProtocolUtils.writeUuid(buf, UUID.randomUUID());
    ProtocolUtils.writeVarInt(buf, 5); // index
    buf.writeBoolean(signed);
    if (signed) {
      buf.writeZero(256);
    }
    ProtocolUtils.writeString(buf, "hello");
    return buf;
  }
}
