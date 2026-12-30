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
import static org.junit.jupiter.api.Assertions.assertSame;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

/** Entity ids that sit inside another entity's packets: owners, targets, hooked entities. */
class SeamlessEntityReferencesTest {

  private static final int CLIENT_ID = 7;
  // Multi-byte varint, so rewrites change the packet length.
  private static final int BACKEND_ID = 300;
  private static final int ROCKET_ID = 4000;
  private static final int BOBBER_ID = 4001;
  private static final int GUARDIAN_ID = 4002;

  // 26.2
  private static final int ADD_ENTITY = 0x01;
  private static final int SET_ENTITY_DATA = 0x63;
  private static final int REMOVE_ENTITIES = 0x4D;
  private static final int FISHING_BOBBER = 157;
  private static final int FIREWORK_ROCKET = 53;
  private static final int GUARDIAN = 63;
  private static final int FALLING_BLOCK = 51;

  private final SeamlessPacketIds.Table ids =
      SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_26_2);
  private final SeamlessEntityIdRemapper remapper =
      new SeamlessEntityIdRemapper(CLIENT_ID, BACKEND_ID, ids);

  private static ByteBuf addEntity(ProtocolVersion version, int id, int type, int data,
      byte[] velocity) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeVarInt(buf, ADD_ENTITY);
    ProtocolUtils.writeVarInt(buf, id);
    buf.writeLong(1).writeLong(2); // UUID
    ProtocolUtils.writeVarInt(buf, type);
    buf.writeDouble(1.5).writeDouble(64).writeDouble(-3);
    if (version.noLessThan(ProtocolVersion.MINECRAFT_1_21_9)) {
      buf.writeBytes(velocity);
      buf.writeByte(10).writeByte(20).writeByte(30);
      ProtocolUtils.writeVarInt(buf, data);
    } else {
      buf.writeByte(10).writeByte(20).writeByte(30);
      ProtocolUtils.writeVarInt(buf, data);
      buf.writeShort(1).writeShort(2).writeShort(3);
    }
    return buf;
  }

  private static ByteBuf entityData(int id, int... entries) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeVarInt(buf, SET_ENTITY_DATA);
    ProtocolUtils.writeVarInt(buf, id);
    for (int entry : entries) {
      buf.writeByte(entry);
    }
    return buf.writeByte(0xFF);
  }

  private static int[] varInt(int value) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeVarInt(buf, value);
    final int[] bytes = new int[buf.readableBytes()];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = buf.readUnsignedByte();
    }
    return bytes;
  }

  private static int[] join(int[]... parts) {
    return java.util.Arrays.stream(parts).flatMapToInt(java.util.Arrays::stream).toArray();
  }

  private void spawn(int id, int type) {
    remapper.rewriteClientbound(addEntity(ProtocolVersion.MINECRAFT_26_2, id, type, 0,
        new byte[] {0}));
  }

  private static void assertBytes(ByteBuf expected, ByteBuf actual) {
    assertEquals(ByteBufUtil.hexDump(expected), ByteBufUtil.hexDump(actual));
  }

  @Test
  void translatesBobberOwners() {
    // velocity at rest, moving, and moving fast enough to need the extra VarInt
    for (byte[] velocity : new byte[][] {{0}, {1, 2, 3, 4, 5, 6}, {5, 2, 3, 4, 5, 6, 9}}) {
      final ByteBuf out = remapper.rewriteClientbound(addEntity(ProtocolVersion.MINECRAFT_26_2,
          BOBBER_ID, FISHING_BOBBER, BACKEND_ID, velocity));
      assertBytes(addEntity(ProtocolVersion.MINECRAFT_26_2, BOBBER_ID, FISHING_BOBBER,
          CLIENT_ID, velocity), out);
    }
  }

  @Test
  void translatesBobberOwnersWhereVelocityFollows() {
    final ProtocolVersion version = ProtocolVersion.MINECRAFT_1_21_4;
    final SeamlessEntityIdRemapper old = new SeamlessEntityIdRemapper(CLIENT_ID, BACKEND_ID,
        SeamlessPacketIds.forVersion(version));
    final ByteBuf out = old.rewriteClientbound(
        addEntity(version, BOBBER_ID, 148, BACKEND_ID, null));
    assertBytes(addEntity(version, BOBBER_ID, 148, CLIENT_ID, null), out);
    // 148 is something else in 26.2, where the bobber is 157
    final ByteBuf other = addEntity(version, BOBBER_ID, 157, BACKEND_ID, null);
    assertSame(other, old.rewriteClientbound(other));
  }

  @Test
  void leavesDataThatIsNoEntityIdAlone() {
    // a falling block of block state 300, which happens to be the player's id
    final ByteBuf block = addEntity(ProtocolVersion.MINECRAFT_26_2, 4100, FALLING_BLOCK,
        BACKEND_ID, new byte[] {0});
    assertSame(block, remapper.rewriteClientbound(block));
    // but the entity's own id is translated as ever
    final ByteBuf out = remapper.rewriteClientbound(addEntity(ProtocolVersion.MINECRAFT_26_2,
        CLIENT_ID, FALLING_BLOCK, BACKEND_ID, new byte[] {0}));
    assertBytes(addEntity(ProtocolVersion.MINECRAFT_26_2, BACKEND_ID, FALLING_BLOCK,
        BACKEND_ID, new byte[] {0}), out);
  }

  @Test
  void leavesPacketsOfAnotherShapeAlone() {
    final ByteBuf odd = addEntity(ProtocolVersion.MINECRAFT_26_2, BOBBER_ID, FISHING_BOBBER,
        BACKEND_ID, new byte[] {0}).writeByte(0);
    assertSame(odd, remapper.rewriteClientbound(odd));
  }

  @Test
  void translatesWhatRocketsAreAttachedTo() {
    spawn(ROCKET_ID, FIREWORK_ROCKET);
    final int[] item = {8, 7, 1, 2, 3};
    // attached-to as the last entry, and followed by "shot at angle"
    for (int[] tail : new int[][] {{}, {10, 8, 0}, {10, 8, 1}}) {
      final ByteBuf out = remapper.rewriteClientbound(entityData(ROCKET_ID,
          join(item, new int[] {9, 19}, varInt(BACKEND_ID + 1), tail)));
      assertBytes(entityData(ROCKET_ID,
          join(item, new int[] {9, 19}, varInt(CLIENT_ID + 1), tail)), out);
    }
    // another entity that got the client's id is moved the other way
    final ByteBuf out = remapper.rewriteClientbound(entityData(ROCKET_ID,
        join(new int[] {9, 19}, varInt(CLIENT_ID + 1))));
    assertBytes(entityData(ROCKET_ID, join(new int[] {9, 19}, varInt(BACKEND_ID + 1))), out);
  }

  @Test
  void leavesRocketsOfSomeoneElseAlone() {
    spawn(ROCKET_ID, FIREWORK_ROCKET);
    final ByteBuf other = entityData(ROCKET_ID, join(new int[] {9, 19}, varInt(42 + 1)));
    assertSame(other, remapper.rewriteClientbound(other));
    final ByteBuf unattached = entityData(ROCKET_ID, 9, 19, 0);
    assertSame(unattached, remapper.rewriteClientbound(unattached));
    final ByteBuf itemOnly = entityData(ROCKET_ID, 8, 7, 1, 2, 3);
    assertSame(itemOnly, remapper.rewriteClientbound(itemOnly));
  }

  @Test
  void looksOnlyIntoEntitiesItSawSpawn() {
    // the same bytes on an entity of unknown type: health, air, a name could end like this
    final ByteBuf unknown = entityData(4200, join(new int[] {9, 19}, varInt(BACKEND_ID + 1)));
    assertSame(unknown, remapper.rewriteClientbound(unknown));

    spawn(ROCKET_ID, FIREWORK_ROCKET);
    final ByteBuf remove = Unpooled.buffer();
    ProtocolUtils.writeVarInt(remove, REMOVE_ENTITIES);
    ProtocolUtils.writeVarInt(remove, 1);
    ProtocolUtils.writeVarInt(remove, ROCKET_ID);
    assertSame(remove, remapper.rewriteClientbound(remove));
    final ByteBuf gone = entityData(ROCKET_ID, join(new int[] {9, 19}, varInt(BACKEND_ID + 1)));
    assertSame(gone, remapper.rewriteClientbound(gone));
  }

  @Test
  void translatesWhatBobbersHaveHooked() {
    spawn(BOBBER_ID, FISHING_BOBBER);
    for (int[] tail : new int[][] {{}, {9, 8, 0}, {9, 8, 1}}) {
      final ByteBuf out = remapper.rewriteClientbound(entityData(BOBBER_ID,
          join(new int[] {8, 1}, varInt(BACKEND_ID + 1), tail)));
      assertBytes(entityData(BOBBER_ID,
          join(new int[] {8, 1}, varInt(CLIENT_ID + 1), tail)), out);
    }
    final ByteBuf biting = entityData(BOBBER_ID, 9, 8, 1);
    assertSame(biting, remapper.rewriteClientbound(biting));
  }

  @Test
  void translatesWhatGuardiansAimAt() {
    spawn(GUARDIAN_ID, GUARDIAN);
    final ByteBuf out = remapper.rewriteClientbound(entityData(GUARDIAN_ID,
        join(new int[] {16, 8, 1, 17, 1}, varInt(BACKEND_ID))));
    assertBytes(entityData(GUARDIAN_ID,
        join(new int[] {16, 8, 1, 17, 1}, varInt(CLIENT_ID))), out);
    final ByteBuf idle = entityData(GUARDIAN_ID, 17, 1, 0);
    assertSame(idle, remapper.rewriteClientbound(idle));
  }

  @Test
  void theSerializerOfAnOptionalIntMovesWithTheVersion() {
    final ProtocolVersion version = ProtocolVersion.MINECRAFT_1_21_4;
    final SeamlessEntityIdRemapper old = new SeamlessEntityIdRemapper(CLIENT_ID, BACKEND_ID,
        SeamlessPacketIds.forVersion(version));
    old.rewriteClientbound(addEntity(version, ROCKET_ID, 51, 0, null));
    final ByteBuf as262 = Unpooled.buffer();
    ProtocolUtils.writeVarInt(as262, 0x5D); // Set Entity Data in 1.21.4
    ProtocolUtils.writeVarInt(as262, ROCKET_ID);
    as262.writeByte(9).writeByte(19).writeBytes(new byte[] {(byte) 0xAD, 0x02}).writeByte(0xFF);
    assertSame(as262, old.rewriteClientbound(as262));
    final ByteBuf as1214 = as262.copy().setByte(4, 20);
    final ByteBuf out = old.rewriteClientbound(as1214);
    assertFalse(out == as1214);
    assertEquals(CLIENT_ID + 1, out.getByte(out.writerIndex() - 2));
  }

  @Test
  void spectatingNamesTheEntityPlusOne() {
    final int spectate = ids.serverbound().spectate();
    final ByteBuf in = Unpooled.buffer();
    ProtocolUtils.writeVarInt(in, spectate);
    ProtocolUtils.writeVarInt(in, CLIENT_ID + 1);
    final ByteBuf out = remapper.rewriteServerbound(in);
    ProtocolUtils.readVarInt(out);
    assertEquals(BACKEND_ID + 1, ProtocolUtils.readVarInt(out));

    final ByteBuf none = Unpooled.buffer();
    ProtocolUtils.writeVarInt(none, spectate);
    ProtocolUtils.writeVarInt(none, 0);
    assertSame(none, remapper.rewriteServerbound(none));
    // one above the player's id is another entity
    final ByteBuf neighbour = Unpooled.buffer();
    ProtocolUtils.writeVarInt(neighbour, spectate);
    ProtocolUtils.writeVarInt(neighbour, CLIENT_ID);
    assertSame(neighbour, remapper.rewriteServerbound(neighbour));
  }
}
