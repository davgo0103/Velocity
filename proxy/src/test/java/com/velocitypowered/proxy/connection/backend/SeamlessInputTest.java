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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SeamlessInputTest {

  private static final int CLIENT_ID = 7;
  private static final int BACKEND_ID = 300; // ac 02

  private final SeamlessPacketIds.Table ids =
      SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_26_2);
  private final SeamlessInput input = new SeamlessInput();
  private final List<String> toServer = new ArrayList<>();
  private final List<String> toClient = new ArrayList<>();
  private final MinecraftConnection target = connection(toServer);
  private final MinecraftConnection client = connection(toClient);

  private static MinecraftConnection connection(List<String> written) {
    final MinecraftConnection connection = mock(MinecraftConnection.class);
    doAnswer(call -> written.add(ByteBufUtil.hexDump((ByteBuf) call.getArgument(0))))
        .when(connection).delayedWrite(any());
    doAnswer(call -> {
      written.add(ByteBufUtil.hexDump((ByteBuf) call.getArgument(0)));
      return null;
    }).when(connection).write(any());
    return connection;
  }

  private static ByteBuf packet(int id, int... body) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeVarInt(buf, id);
    for (int b : body) {
      buf.writeByte(b);
    }
    return buf;
  }

  /** A packet from the client; calls back as the session handler does once it is written. */
  private void fromClient(SeamlessPacketIds.Table ids, ByteBuf buf) {
    if (input.observeServerbound(buf, ids)) {
      input.forwarded(target, client, ids, BACKEND_ID, CLIENT_ID);
    }
  }

  private void fromClient(ByteBuf buf) {
    fromClient(ids, buf);
  }

  private void ownFlags(int flags) {
    input.observeEntityData(packet(0x63, CLIENT_ID, 0, 0, flags, 0xFF), CLIENT_ID);
  }

  @Test
  void tellsTheTargetWhatTheClientWillNotSayAgain() {
    fromClient(packet(0x2A, CLIENT_ID, 1, 0)); // start sprinting
    fromClient(packet(0x2B, 0x21)); // forward and shift held
    assertEquals(0x0A, input.flags());

    input.hotSwapped(target, ids, BACKEND_ID, true);
    assertEquals(List.of("2b21", "2aac020100"), toServer);
  }

  @Test
  void tellsNothingThatIsNotSo() {
    fromClient(packet(0x2A, CLIENT_ID, 1, 0));
    fromClient(packet(0x2A, CLIENT_ID, 2, 0)); // stopped sprinting
    fromClient(packet(0x2B, 0x01));
    fromClient(packet(0x2B, 0x00)); // let go of every key
    input.hotSwapped(target, ids, BACKEND_ID, true);
    assertTrue(toServer.isEmpty());
    assertEquals(0, input.flags());
  }

  @Test
  void glidingWaitsUntilTheTargetKnowsThePlayerIsInTheAir() {
    fromClient(packet(0x2A, CLIENT_ID, 1, 0)); // sprinting
    fromClient(packet(0x2A, CLIENT_ID, 6, 0)); // start fall flying
    assertEquals(0x88, input.flags());

    input.hotSwapped(target, ids, BACKEND_ID, true);
    fromClient(packet(0x1E, 1, 2, 3, 0)); // a movement the target does not read yet
    assertTrue(toServer.isEmpty());
    fromClient(packet(0x00, 5)); // teleport confirmed
    assertTrue(toServer.isEmpty());
    fromClient(packet(0x1F, 1, 2, 3, 0)); // in the air
    // the glide first: any answer to the others would end it on the client
    assertEquals(List.of("2aac020600", "2aac020100"), toServer);
    assertTrue(toClient.isEmpty());

    fromClient(packet(0x1F, 1, 2, 3, 0));
    assertEquals(2, toServer.size()); // told once
  }

  @Test
  void glidingThatEndedOnTheGroundIsEndedOnTheClient() {
    fromClient(packet(0x2A, CLIENT_ID, 6, 0));
    input.hotSwapped(target, ids, BACKEND_ID, true);
    fromClient(packet(0x00, 5));
    fromClient(packet(0x21, 0x01)); // on the ground
    assertTrue(toServer.isEmpty());
    assertEquals(List.of("6307000000ff"), toClient);
    assertEquals(0, input.flags());
  }

  @Test
  void serversEndGliding() {
    fromClient(packet(0x2A, CLIENT_ID, 6, 0));
    input.observeEntityData(packet(0x63, 42, 0, 0, 0x00, 0xFF), CLIENT_ID); // someone else
    input.observeEntityData(packet(0x63, CLIENT_ID, 1, 1, 0x00, 0xFF), CLIENT_ID); // air only
    assertEquals(0x80, input.flags());
    ownFlags(0x08);
    assertEquals(0, input.flags()); // sprinting is what the client says, not the server

    ownFlags(0x80);
    assertEquals(0x80, input.flags());
  }

  @Test
  void clientsThatReloadTheirWorldAreWaitedFor() {
    fromClient(packet(0x2A, CLIENT_ID, 1, 0));
    assertFalse(input.awaitsLoaded());
    input.hotSwapped(target, ids, BACKEND_ID, false);
    assertTrue(toServer.isEmpty());
    assertTrue(input.awaitsLoaded());
    input.loaded(target, ids, BACKEND_ID);
    assertEquals(List.of("2aac020100"), toServer);
    assertFalse(input.awaitsLoaded());
  }

  @Test
  void newPlayerObjectsStartOver() {
    fromClient(packet(0x2A, CLIENT_ID, 1, 0));
    fromClient(packet(0x2B, 0x20));
    input.observeRespawn(packet(0x53, 9, 9, 0x03)); // keeps its data: a change of dimension
    assertEquals(0x0A, input.flags());
    input.observeRespawn(packet(0x53, 9, 9, 0x00)); // after a death
    assertEquals(0, input.flags());

    fromClient(packet(0x2A, CLIENT_ID, 1, 0));
    input.reset();
    input.hotSwapped(target, ids, BACKEND_ID, true);
    assertTrue(toServer.isEmpty());
  }

  @Test
  void olderClientsNumberTheirActionsDifferently() {
    final SeamlessPacketIds.Table old =
        SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21_4);
    fromClient(old, packet(0x28, CLIENT_ID, 0, 0)); // press shift
    fromClient(old, packet(0x28, CLIENT_ID, 3, 0)); // start sprinting
    fromClient(old, packet(0x29, 0x20)); // keys
    assertEquals(0x0A, input.flags());
    input.hotSwapped(target, old, BACKEND_ID, true);
    assertEquals(List.of("2920", "28ac020000", "28ac020300"), toServer);

    // before 1.21.2 the packet of that name steered a vehicle
    final SeamlessPacketIds.Table older =
        SeamlessPacketIds.forVersion(ProtocolVersion.MINECRAFT_1_21);
    toServer.clear();
    input.reset();
    fromClient(older, packet(0x26, 0, 0, 0, 0, 0, 0, 0, 0, 0x02));
    fromClient(older, packet(0x25, CLIENT_ID, 8, 0)); // start fall flying
    assertEquals(0x80, input.flags());
    input.hotSwapped(target, older, BACKEND_ID, true);
    fromClient(older, packet(0x00, 5));
    fromClient(older, packet(0x1A, 1, 2, 3, 0));
    assertEquals(List.of("25ac020800"), toServer);
  }
}
