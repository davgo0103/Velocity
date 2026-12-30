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
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The world a client has loaded: the one named by the last JoinGame or Respawn it was sent. A
 * hot-swap sends neither, so the proxy has to know whether the target puts the player into that
 * same world. If it does not, the client draws the target's terrain into the old world, under
 * the old sky, and disconnects if the two worlds differ in height.
 *
 * @param key  the world's name, for example minecraft:overworld
 * @param type the world's dimension type: its registry id since 1.20.5, its name before
 */
public record SeamlessWorld(String key, String type) {

  /**
   * Decides whether a hot-swap has to send the client the Respawn of a regular switch, which
   * makes it build a new level and show the loading screen.
   *
   * <p>It has to when the player is dead, when either world is unknown, and when the client's
   * level cannot hold the target's world: the two differ in depth, height or sky light. Between
   * two worlds of the same shape it is a choice: without the Respawn nothing shows on screen,
   * but the client keeps the name, the sky and the other looks of the world it came from until
   * a server sends it to another world.</p>
   *
   * @param client      the world the client has loaded, or null if unknown
   * @param target      the world the target puts the player into, or null if unknown
   * @param dead        whether the client shows the death screen
   * @param everyChange whether every change of world is to reload
   * @param registries  the registries the client holds, or null if unknown
   * @return true if the Respawn is to be sent
   */
  public static boolean needsReload(@Nullable SeamlessWorld client,
      @Nullable SeamlessWorld target, boolean dead, boolean everyChange,
      RegistryFingerprint.@Nullable Result registries) {
    if (client == null || target == null || dead) {
      return true;
    }
    if (client.key().equals(target.key())) {
      return false;
    }
    if (everyChange || registries == null) {
      return true;
    }
    try {
      return !registries.sameWorldShape(Integer.parseInt(client.type()),
          Integer.parseInt(target.type()));
    } catch (NumberFormatException e) {
      return true; // before 1.20.5 the type is a name, and the registries are not read
    }
  }

  /**
   * Reads the world of a JoinGame.
   *
   * @param joinGame the packet
   * @param version  the protocol version of the connection
   * @return the world, or null if the packet does not name one
   */
  public static @Nullable SeamlessWorld of(JoinGamePacket joinGame, ProtocolVersion version) {
    if (joinGame.getDimensionInfo() == null || joinGame.getDimensionInfo().getLevelName() == null) {
      return null;
    }
    return new SeamlessWorld(joinGame.getDimensionInfo().getLevelName(),
        version.noLessThan(ProtocolVersion.MINECRAFT_1_20_5)
            ? Integer.toString(joinGame.getDimension())
            : joinGame.getDimensionInfo().getRegistryIdentifier());
  }

  /**
   * Reads the world of a raw Respawn packet, which starts with these two fields in every
   * version since 1.20.2.
   *
   * @param buf     the raw packet; left untouched
   * @param version the protocol version of the connection
   * @return the world, or null if the packet cannot be read
   */
  public static @Nullable SeamlessWorld ofRespawn(ByteBuf buf, ProtocolVersion version) {
    try {
      final ByteBuf in = buf.duplicate();
      ProtocolUtils.readVarInt(in); // packet id
      final String type = version.noLessThan(ProtocolVersion.MINECRAFT_1_20_5)
          ? Integer.toString(ProtocolUtils.readVarInt(in)) : ProtocolUtils.readString(in);
      return new SeamlessWorld(ProtocolUtils.readString(in), type);
    } catch (RuntimeException e) {
      return null;
    }
  }
}
