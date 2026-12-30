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

import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_20_2;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_20_3;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_20_5;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_21;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_21_11;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_21_2;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_21_4;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_21_5;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_21_6;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_21_7;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_1_21_9;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_26_1;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_26_2;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_26_3;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_26_4;
import static com.velocitypowered.api.network.ProtocolVersion.MINECRAFT_26_4_1;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.StateRegistry;
import com.velocitypowered.proxy.protocol.packet.ClientboundSoundEntityPacket;
import com.velocitypowered.proxy.protocol.packet.RespawnPacket;
import com.velocitypowered.proxy.protocol.packet.config.ClientboundServerLinksPacket;
import io.netty.buffer.ByteBuf;
import java.util.EnumMap;
import java.util.Map;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Per-protocol-version packet ids that seamless transfers need but Velocity does not decode.
 *
 * <p>The client and backend connections always share a protocol version in Velocity, so ids are
 * selected automatically from the connection's version. The table between the GENERATED markers
 * is produced by {@code scripts/seamless-packet-ids.py} from ViaVersion's packet enums — do not
 * edit it by hand. A version missing from the table is not eligible for seamless transfers (the
 * regular switch is used instead), and {@code SeamlessPacketIdsTest} fails the build while any
 * version Velocity supports is missing, so a new Minecraft release cannot silently degrade.</p>
 *
 * <p>The Respawn and Entity Sound ids are not part of the table: Velocity registers
 * {@link RespawnPacket} and {@link ClientboundSoundEntityPacket} encode-only, so their ids are
 * looked up from {@link StateRegistry} and can never drift from Velocity's own mapping.</p>
 */
public final class SeamlessPacketIds {

  /** Packet layout: not an entity packet that needs id remapping. */
  static final byte LAYOUT_NONE = 0;
  /** Packet layout: the first field is a VarInt entity id. */
  static final byte LAYOUT_LEADING_VARINT = 1;
  /** Packet layout: the first field is an Int entity id (Entity Event). */
  static final byte LAYOUT_LEADING_INT = 2;
  /** Packet layout: two Int entity ids (Set Entity Link). */
  static final byte LAYOUT_TWO_INTS = 3;
  /** Packet layout: two VarInt entity ids (Take Item Entity). */
  static final byte LAYOUT_TWO_VARINTS = 4;
  /** Packet layout: VarInt vehicle id, then a VarInt-prefixed list of ids (Set Passengers). */
  static final byte LAYOUT_PASSENGERS = 5;
  /** Packet layout: a VarInt-prefixed list of VarInt entity ids (Remove Entities). */
  static final byte LAYOUT_VARINT_LIST = 6;
  /** Packet layout: a sound and its VarInt source, then a VarInt entity id (Entity Sound). */
  static final byte LAYOUT_ENTITY_SOUND = 7;
  /** Packet layout: Add Entity, whose trailing data is the owner's id for some entity types. */
  static final byte LAYOUT_ADD_ENTITY = 8;
  /** Packet layout: Set Entity Data, whose entries hold another entity's id for some types. */
  static final byte LAYOUT_ENTITY_DATA = 9;
  /** Packet layout: the first field is a VarInt holding an entity id plus one, or 0 for none. */
  static final byte LAYOUT_LEADING_VARINT_PLUS_ONE = 10;

  private static final Map<ProtocolVersion, Entities> ENTITIES =
      new EnumMap<>(ProtocolVersion.class);

  static {
    // By hand, from ViaVersion's EntityDataTypes classes and its Mappings repository, checked
    // against minecraft-data up to 26.1 and the 26.1, 26.2 and 26.3 clients. These move in
    // nearly every release; a version without a line here only loses the rewrites that need one.
    entities(MINECRAFT_1_20_2, 19, 123, 37, 46, 25);
    entities(MINECRAFT_1_20_3, 19, 125, 38, 47, 26);
    entities(MINECRAFT_1_20_5, 20, 129, 41, 50, 29);
    entities(MINECRAFT_1_21, 20, 129, 41, 50, 29);
    entities(MINECRAFT_1_21_2, 20, 149, 52, 61, 39);
    entities(MINECRAFT_1_21_4, 20, 148, 51, 60, 38);
    entities(MINECRAFT_1_21_5, 20, 149, 51, 60, 38);
    entities(MINECRAFT_1_21_6, 20, 150, 51, 61, 38);
    entities(MINECRAFT_1_21_7, 20, 150, 51, 61, 38);
    entities(MINECRAFT_1_21_9, 19, 152, 52, 62, 39);
    entities(MINECRAFT_1_21_11, 19, 156, 53, 63, 40);
    entities(MINECRAFT_26_1, 19, 156, 53, 63, 40);
    entities(MINECRAFT_26_2, 19, 157, 53, 63, 40);
    entities(MINECRAFT_26_3, 19, 160, 54, 64, 41);
    entities(MINECRAFT_26_4, 19, 162, 54, 65, 41);
    entities(MINECRAFT_26_4_1, 19, 162, 54, 65, 41);
  }

  private static final Map<ProtocolVersion, Table> TABLES = new EnumMap<>(ProtocolVersion.class);

  static {
    // GENERATED by scripts/seamless-packet-ids.py — begin
    table(MINECRAFT_1_20_2, 0x01, 0x02, 0x40, 0x0C, 0x20, 0x37, 0x1D, 0x55, 0x6A, 0x5B,
        ids(0x01, 0x02, 0x54, 0x6D, 0x6E, 0x41, 0x56, 0x22, 0x19,
            0x3A, 0x4E, 0x2C, 0x2D, 0x2E, 0x44, 0x6B, 0x57, 0x03),
        ids(0x12, 0x21),
        ids(0x54, 0x5A, 0x31, 0x21, 0x12, -1, 0x17, 0x4E, 0x3A),
        ids(-1, 0x0E, 0x21, -1, -1, 0x00, 0x16, 0x17, 0x18,
            0x19));
    table(MINECRAFT_1_20_3, 0x01, 0x02, 0x40, 0x0C, 0x20, 0x37, 0x1D, 0x57, 0x6C, 0x5D,
        ids(0x01, 0x02, 0x56, 0x71, 0x72, 0x41, 0x58, 0x22, 0x19,
            0x3A, 0x50, 0x2C, 0x2D, 0x2E, 0x46, 0x6D, 0x59, 0x03),
        ids(0x13, 0x22),
        ids(0x56, 0x5C, 0x31, 0x21, 0x12, -1, 0x17, 0x50, 0x3A),
        ids(-1, 0x0E, 0x22, -1, -1, 0x00, 0x17, 0x18, 0x19,
            0x1A));
    table(MINECRAFT_1_20_5, 0x01, 0x02, 0x42, 0x0C, 0x22, 0x39, 0x1F, 0x59, 0x6F, 0x5F,
        ids(0x01, 0x02, 0x58, 0x75, 0x76, 0x43, 0x5A, 0x24, 0x1A,
            0x3C, 0x52, 0x2E, 0x2F, 0x30, 0x48, 0x70, 0x5B, 0x03),
        ids(0x16, 0x25),
        ids(0x58, 0x5E, 0x33, 0x23, 0x12, -1, 0x18, 0x52, 0x3C),
        ids(-1, 0x0F, 0x25, -1, -1, 0x00, 0x1A, 0x1B, 0x1C,
            0x1D));
    table(MINECRAFT_1_21, 0x01, 0x02, 0x42, 0x0C, 0x22, 0x39, 0x1F, 0x59, 0x6F, 0x5F,
        ids(0x01, 0x02, 0x58, 0x75, 0x76, 0x43, 0x5A, 0x24, 0x1A,
            0x3C, 0x52, 0x2E, 0x2F, 0x30, 0x48, 0x70, 0x5B, 0x03),
        ids(0x16, 0x25),
        ids(0x58, 0x5E, 0x33, 0x23, 0x12, -1, 0x18, 0x52, 0x3C),
        ids(-1, 0x0F, 0x25, -1, -1, 0x00, 0x1A, 0x1B, 0x1C,
            0x1D));
    table(MINECRAFT_1_21_2, 0x01, 0x02, 0x47, 0x0C, 0x23, 0x3B, 0x1F, 0x5E, 0x76, 0x65,
        ids(0x01, 0x02, 0x5D, 0x7C, 0x7D, 0x48, 0x5F, 0x25, 0x1A,
            0x3E, 0x57, 0x2F, 0x30, 0x32, 0x4D, 0x77, 0x20, 0x60,
            0x03),
        ids(0x18, 0x27),
        ids(0x5D, 0x64, 0x35, 0x24, 0x12, -1, 0x18, 0x57, 0x3E),
        ids(-1, 0x11, 0x27, 0x28, -1, 0x00, 0x1C, 0x1D, 0x1E,
            0x1F));
    table(MINECRAFT_1_21_4, 0x01, 0x02, 0x47, 0x0C, 0x23, 0x3B, 0x1F, 0x5E, 0x76, 0x65,
        ids(0x01, 0x02, 0x5D, 0x7C, 0x7D, 0x48, 0x5F, 0x25, 0x1A,
            0x3E, 0x57, 0x2F, 0x30, 0x32, 0x4D, 0x77, 0x20, 0x60,
            0x03),
        ids(0x18, 0x28, 0x23),
        ids(0x5D, 0x64, 0x35, 0x24, 0x12, -1, 0x18, 0x57, 0x3E),
        ids(-1, 0x11, 0x28, 0x29, 0x2A, 0x00, 0x1C, 0x1D, 0x1E,
            0x1F));
    table(MINECRAFT_1_21_5, 0x01, -1, 0x46, 0x0B, 0x22, 0x3A, 0x1E, 0x5D, 0x75, 0x64,
        ids(0x01, 0x5C, 0x7C, 0x7D, 0x47, 0x5E, 0x24, 0x19, 0x3D,
            0x56, 0x2E, 0x2F, 0x31, 0x4C, 0x76, 0x1F, 0x5F, 0x02),
        ids(0x18, 0x28, 0x23),
        ids(0x5C, 0x63, 0x34, 0x23, 0x11, -1, 0x17, 0x56, 0x3D),
        ids(-1, 0x11, 0x28, 0x29, 0x2A, 0x00, 0x1C, 0x1D, 0x1E,
            0x1F));
    table(MINECRAFT_1_21_6, 0x01, -1, 0x46, 0x0B, 0x22, 0x3A, 0x1E, 0x5D, 0x75, 0x64,
        ids(0x01, 0x5C, 0x7C, 0x7D, 0x47, 0x5E, 0x24, 0x19, 0x3D,
            0x56, 0x2E, 0x2F, 0x31, 0x4C, 0x76, 0x1F, 0x5F, 0x02),
        ids(0x19, 0x29, 0x24),
        ids(0x5C, 0x63, 0x34, 0x23, 0x11, 0x84, 0x17, 0x56, 0x3D),
        ids(-1, 0x12, 0x29, 0x2A, 0x2B, 0x00, 0x1D, 0x1E, 0x1F,
            0x20));
    table(MINECRAFT_1_21_7, 0x01, -1, 0x46, 0x0B, 0x22, 0x3A, 0x1E, 0x5D, 0x75, 0x64,
        ids(0x01, 0x5C, 0x7C, 0x7D, 0x47, 0x5E, 0x24, 0x19, 0x3D,
            0x56, 0x2E, 0x2F, 0x31, 0x4C, 0x76, 0x1F, 0x5F, 0x02),
        ids(0x19, 0x29, 0x24),
        ids(0x5C, 0x63, 0x34, 0x23, 0x11, 0x84, 0x17, 0x56, 0x3D),
        ids(-1, 0x12, 0x29, 0x2A, 0x2B, 0x00, 0x1D, 0x1E, 0x1F,
            0x20));
    table(MINECRAFT_1_21_9, 0x01, -1, 0x4B, 0x0B, 0x26, 0x3F, 0x22, 0x62, 0x7A, 0x69,
        ids(0x01, 0x61, 0x81, 0x82, 0x4C, 0x63, 0x29, 0x19, 0x42,
            0x5B, 0x33, 0x34, 0x36, 0x51, 0x7B, 0x23, 0x64, 0x02),
        ids(0x19, 0x29, 0x24),
        ids(0x61, 0x68, 0x39, 0x28, 0x11, 0x89, 0x17, 0x5B, 0x42),
        ids(-1, 0x12, 0x29, 0x2A, 0x2B, 0x00, 0x1D, 0x1E, 0x1F,
            0x20));
    table(MINECRAFT_1_21_11, 0x01, -1, 0x4B, 0x0B, 0x26, 0x3F, 0x22, 0x62, 0x7A, 0x69,
        ids(0x01, 0x61, 0x81, 0x82, 0x4C, 0x63, 0x29, 0x19, 0x42,
            0x5B, 0x33, 0x34, 0x36, 0x51, 0x7B, 0x23, 0x64, 0x02),
        ids(0x19, 0x29, 0x24),
        ids(0x61, 0x68, 0x39, 0x28, 0x11, 0x89, 0x17, 0x5B, 0x42),
        ids(-1, 0x12, 0x29, 0x2A, 0x2B, 0x00, 0x1D, 0x1E, 0x1F,
            0x20));
    table(MINECRAFT_26_1, 0x01, -1, 0x4D, 0x0B, 0x26, 0x41, 0x22, 0x64, 0x7C, 0x6B,
        ids(0x01, 0x63, 0x83, 0x84, 0x4E, 0x65, 0x2A, 0x19, 0x44,
            0x5D, 0x35, 0x36, 0x38, 0x53, 0x7D, 0x23, 0x66, 0x02),
        ids(0x1A, 0x01, 0x2A, 0x25),
        ids(0x63, 0x6A, 0x3B, 0x29, 0x11, 0x8B, 0x17, 0x5D, 0x44),
        ids(0x3E, 0x13, 0x2A, 0x2B, 0x2C, 0x00, 0x1E, 0x1F, 0x20,
            0x21));
    table(MINECRAFT_26_2, 0x01, -1, 0x4D, 0x0B, 0x26, 0x41, 0x22, 0x64, 0x7C, 0x6B,
        ids(0x01, 0x63, 0x83, 0x84, 0x4E, 0x65, 0x2A, 0x19, 0x44,
            0x5D, 0x35, 0x36, 0x38, 0x53, 0x7D, 0x23, 0x66, 0x02),
        ids(0x1A, 0x01, 0x2A, 0x25),
        ids(0x63, 0x6A, 0x3B, 0x29, 0x11, 0x8B, 0x17, 0x5D, 0x44),
        ids(0x3E, 0x13, 0x2A, 0x2B, 0x2C, 0x00, 0x1E, 0x1F, 0x20,
            0x21));
    table(MINECRAFT_26_3, 0x01, -1, 0x4E, 0x0B, 0x27, 0x42, 0x22, 0x66, 0x7F, 0x6D,
        ids(0x01, 0x65, 0x86, 0x87, 0x4F, 0x67, 0x2B, 0x19, 0x45,
            0x5F, 0x36, 0x37, 0x39, 0x55, 0x80, 0x23, 0x68, 0x02,
            0x7B),
        ids(0x1A, 0x01, 0x2A, 0x25),
        ids(0x65, 0x6C, 0x3C, 0x2A, 0x11, 0x8E, 0x17, 0x5F, 0x45),
        ids(0x3F, 0x13, 0x2A, 0x2B, 0x2C, 0x00, 0x1E, 0x1F, 0x20,
            0x21));
    table(MINECRAFT_26_4, 0x01, -1, 0x4F, 0x0C, 0x28, 0x43, 0x23, 0x67, 0x80, 0x6E,
        ids(0x01, 0x66, 0x87, 0x88, 0x50, 0x68, 0x2C, 0x1A, 0x46,
            0x60, 0x37, 0x38, 0x3A, 0x56, 0x81, 0x24, 0x69, 0x02,
            0x03, 0x7C),
        ids(0x1A, 0x01, 0x2A, 0x25),
        ids(0x66, 0x6D, 0x3D, 0x2B, 0x12, 0x8F, 0x18, 0x60, 0x46),
        ids(0x3F, 0x13, 0x2A, 0x2B, 0x2C, 0x00, 0x1E, 0x1F, 0x20,
            0x21));
    table(MINECRAFT_26_4_1, 0x01, -1, 0x4F, 0x0C, 0x28, 0x43, 0x23, 0x67, 0x80, 0x6E,
        ids(0x01, 0x66, 0x87, 0x88, 0x50, 0x68, 0x2C, 0x1A, 0x46,
            0x60, 0x37, 0x38, 0x3A, 0x56, 0x81, 0x24, 0x69, 0x02,
            0x03, 0x7C),
        ids(0x1A, 0x01, 0x2A, 0x25),
        ids(0x66, 0x6D, 0x3D, 0x2B, 0x12, 0x8F, 0x18, 0x60, 0x46),
        ids(0x3F, 0x13, 0x2A, 0x2B, 0x2C, 0x00, 0x1E, 0x1F, 0x20,
            0x21));
    // GENERATED by scripts/seamless-packet-ids.py — end
  }

  private SeamlessPacketIds() {
  }

  /**
   * The packet ids of one protocol version.
   *
   * @param addEntity          clientbound Spawn Entity
   * @param addExperienceOrb   clientbound Spawn Experience Orb, or -1 (merged into Spawn Entity
   *                           since 1.21.5)
   * @param removeEntities     clientbound Remove Entities
   * @param chunkBatchFinished clientbound Chunk Batch Finished (the commit trigger)
   * @param gameEvent          clientbound Game Event
   * @param playerChat         clientbound Player Chat
   * @param respawn            clientbound Respawn (from {@link StateRegistry})
   * @param waypoint           clientbound Waypoint, or -1 (before 1.21.6)
   * @param entityEvent        clientbound Entity Event
   * @param clientbound        more clientbound packets
   * @param serverbound        more serverbound packets
   * @param entities           entity type ids and the like, or null if unknown for the version
   * @param version            the protocol version
   * @param clientboundLayouts entity-id layout of each clientbound packet id
   * @param serverboundLayouts entity-id layout of each serverbound packet id
   */
  public record Table(int addEntity, int addExperienceOrb, int removeEntities,
                      int chunkBatchFinished, int gameEvent, int playerChat, int respawn,
                      int waypoint, int entityEvent, Clientbound clientbound,
                      Serverbound serverbound, @Nullable Entities entities,
                      ProtocolVersion version, byte[] clientboundLayouts,
                      byte[] serverboundLayouts) {

    /**
     * The ordinal of a Player Command action. The two shift actions led the list until 1.21.6.
     *
     * @param action the ordinal since 1.21.6: 1 start sprinting, 2 stop sprinting, 6 start
     *               fall flying
     * @return the ordinal in this version
     */
    int playerCommand(int action) {
      return version.lessThan(MINECRAFT_1_21_6) ? action + 2 : action;
    }

    /** Whether shift travels as a Player Command (PRESS 0, RELEASE 1): before 1.21.6. */
    boolean shiftIsCommand() {
      return version.lessThan(MINECRAFT_1_21_6);
    }

    /** Whether Add Entity ends with its data field (velocity moved ahead of it in 1.21.9). */
    boolean addEntityDataLast() {
      return version.noLessThan(MINECRAFT_1_21_9);
    }

    /**
     * Returns the entity-id layout of a clientbound packet.
     *
     * @param packetId the packet id
     * @return one of the {@code LAYOUT_*} constants
     */
    byte clientboundLayout(int packetId) {
      return layout(clientboundLayouts, packetId);
    }

    /**
     * Returns the entity-id layout of a serverbound packet.
     *
     * @param packetId the packet id
     * @return one of the {@code LAYOUT_*} constants
     */
    byte serverboundLayout(int packetId) {
      return layout(serverboundLayouts, packetId);
    }

    /**
     * Whether a packet spawns an entity on the client (Spawn Entity / Spawn Experience Orb).
     *
     * @param packetId the packet id
     * @return true for entity spawn packets
     */
    boolean isSpawn(int packetId) {
      return packetId == addEntity || (addExperienceOrb >= 0 && packetId == addExperienceOrb);
    }

    private static byte layout(byte[] layouts, int packetId) {
      return packetId >= 0 && packetId < layouts.length ? layouts[packetId] : LAYOUT_NONE;
    }
  }

  /**
   * More clientbound packet ids of one protocol version; -1 where the version has no such packet.
   *
   * @param setEntityData         Set Entity Data
   * @param setObjective          Set Objective
   * @param openScreen            Open Screen
   * @param mountScreenOpen       Mount Screen Open (Horse Screen Open before 1.21.11)
   * @param containerClose        Container Close
   * @param clearDialog           Clear Dialog (1.21.6+)
   * @param customChatCompletions Custom Chat Completions
   * @param setCamera             Set Camera
   * @param playerCombatKill      Player Combat Kill, which opens the death screen
   */
  public record Clientbound(int setEntityData, int setObjective, int openScreen,
                            int mountScreenOpen, int containerClose, int clearDialog,
                            int customChatCompletions, int setCamera, int playerCombatKill) {
  }

  /**
   * More serverbound packet ids of one protocol version; -1 where the version has no such packet.
   *
   * @param spectate            Spectate Entity, Spectator Action since 26.2
   * @param containerClose      Container Close
   * @param playerCommand       Player Command
   * @param playerInput         Player Input, the pressed keys (1.21.2+)
   * @param playerLoaded        Player Loaded (1.21.4+)
   * @param acceptTeleportation Accept Teleportation
   * @param movePos             Move Player Pos, the first of the four movement packets
   * @param moveStatusOnly      Move Player Status Only, the last of the four
   */
  public record Serverbound(int spectate, int containerClose, int playerCommand, int playerInput,
                            int playerLoaded, int acceptTeleportation, int movePos,
                            int moveStatusOnly) {
  }

  /**
   * What the entity packets of one protocol version need besides packet ids. Entity types are
   * registry ids as Add Entity carries them.
   *
   * @param optionalIntSerializer the entity data serializer of an optional VarInt
   * @param fishingBobber         minecraft:fishing_bobber
   * @param fireworkRocket        minecraft:firework_rocket
   * @param guardian              minecraft:guardian
   * @param elderGuardian         minecraft:elder_guardian
   */
  public record Entities(int optionalIntSerializer, int fishingBobber, int fireworkRocket,
                         int guardian, int elderGuardian) {
  }

  private static void entities(ProtocolVersion version, int optionalIntSerializer,
      int fishingBobber, int fireworkRocket, int guardian, int elderGuardian) {
    ENTITIES.put(version, new Entities(optionalIntSerializer, fishingBobber, fireworkRocket,
        guardian, elderGuardian));
  }

  private static int[] ids(int... ids) {
    return ids;
  }

  private static void table(ProtocolVersion version, int addEntity, int addExperienceOrb,
      int removeEntities, int chunkBatchFinished, int gameEvent, int playerChat,
      int entityEvent, int setEntityLink, int takeItemEntity, int setPassengers,
      int[] clientboundLeadingId, int[] serverboundLeadingId, int[] clientboundOther,
      int[] serverboundOther) {
    final Clientbound more = new Clientbound(clientboundOther[0], clientboundOther[1],
        clientboundOther[2], clientboundOther[3], clientboundOther[4], clientboundOther[5],
        clientboundOther[6], clientboundOther[7], clientboundOther[8]);
    // The four movement packets are consecutive in every version.
    if (serverboundOther[7] != serverboundOther[6] + 1
        || serverboundOther[8] != serverboundOther[6] + 2
        || serverboundOther[9] != serverboundOther[6] + 3) {
      throw new IllegalStateException("movement packets of " + version + " are not in a row");
    }
    final Serverbound moreServerbound = new Serverbound(serverboundOther[0], serverboundOther[1],
        serverboundOther[2], serverboundOther[3], serverboundOther[4], serverboundOther[5],
        serverboundOther[6], serverboundOther[9]);
    final Entities entities = ENTITIES.get(version);
    final byte[] clientbound = new byte[256];
    for (int id : clientboundLeadingId) {
      clientbound[id] = LAYOUT_LEADING_VARINT;
    }
    if (entities != null) {
      clientbound[addEntity] = LAYOUT_ADD_ENTITY;
      clientbound[more.setEntityData()] = LAYOUT_ENTITY_DATA;
    }
    clientbound[entityEvent] = LAYOUT_LEADING_INT;
    clientbound[setEntityLink] = LAYOUT_TWO_INTS;
    clientbound[takeItemEntity] = LAYOUT_TWO_VARINTS;
    clientbound[setPassengers] = LAYOUT_PASSENGERS;
    clientbound[removeEntities] = LAYOUT_VARINT_LIST;
    clientbound[StateRegistry.PLAY
        .getProtocolRegistry(ProtocolUtils.Direction.CLIENTBOUND, version)
        .getPacketId(new ClientboundSoundEntityPacket())] = LAYOUT_ENTITY_SOUND;
    final byte[] serverbound = new byte[256];
    for (int id : serverboundLeadingId) {
      serverbound[id] = LAYOUT_LEADING_VARINT;
    }
    if (moreServerbound.spectate() >= 0) {
      // A plain id in 26.1; since 26.2 an optional one, sent as the id plus one.
      serverbound[moreServerbound.spectate()] = version.lessThan(MINECRAFT_26_2)
          ? LAYOUT_LEADING_VARINT : LAYOUT_LEADING_VARINT_PLUS_ONE;
    }
    final int respawn = StateRegistry.PLAY
        .getProtocolRegistry(ProtocolUtils.Direction.CLIENTBOUND, version)
        .getPacketId(new RespawnPacket());
    // Not a packet Velocity knows, but it directly follows Server Links in every version so far.
    final int waypoint = version.lessThan(MINECRAFT_1_21_6) ? -1 : StateRegistry.PLAY
        .getProtocolRegistry(ProtocolUtils.Direction.CLIENTBOUND, version)
        .getPacketId(new ClientboundServerLinksPacket()) + 1;
    TABLES.put(version, new Table(addEntity, addExperienceOrb, removeEntities, chunkBatchFinished,
        gameEvent, playerChat, respawn, waypoint, entityEvent, more, moreServerbound, entities,
        version, clientbound, serverbound));
  }

  /**
   * Returns the packet id table of a protocol version.
   *
   * @param version the connection's protocol version
   * @return the table, or null if seamless transfers do not support this version
   */
  public static @Nullable Table forVersion(ProtocolVersion version) {
    return TABLES.get(version);
  }

  /**
   * Whether seamless transfers support a protocol version.
   *
   * @param version the connection's protocol version
   * @return true if the version's packet ids are known
   */
  public static boolean isSupported(ProtocolVersion version) {
    return TABLES.containsKey(version);
  }

  /**
   * Fingerprints the "Game Event: start waiting for chunks" packet (event 13, value 0.0f): the
   * payload is exactly [varint Game Event id][unsigned byte 13][float 0.0f].
   *
   * <p>On clients up to 1.21.1, this event unconditionally opens the "loading terrain" screen
   * (vanilla's {@code startWaitingForNewLevel} has no already-in-a-level check — the same flaw
   * kennytv's force-close-loading-screen mod patches client-side), and the screen closes on the
   * next tick when the player's render section is already compiled. Whether a frame renders in
   * between is luck — the intermittent one-frame flash on seamless transfers. Newer clients skip
   * the screen when the level is already loaded. The seamless path therefore drops this event
   * for the whole join sequence of the swapped backend: the shared world is pre-loaded by
   * precondition, so the screen serves no purpose there on any version.</p>
   *
   * @param buf   the raw packet, readerIndex at the packet id
   * @param table the connection's packet id table
   * @return true if this is the level-load-start game event
   */
  public static boolean isLevelLoadStartEvent(ByteBuf buf, Table table) {
    final int readerIndex = buf.readerIndex();
    if (peekVarInt(buf) != table.gameEvent()) {
      return false;
    }
    final int idLength = varIntLength(table.gameEvent());
    return buf.readableBytes() == idLength + 5
        && (buf.getByte(readerIndex + idLength) & 0xFF) == 13
        && buf.getInt(readerIndex + idLength + 1) == 0;
  }

  /**
   * Builds a Game Event packet.
   *
   * @param table the connection's packet id table
   * @param event the game event id
   * @param value the event's float parameter
   * @param alloc a buffer to write into
   * @return {@code alloc}, holding the packet
   */
  public static ByteBuf gameEvent(Table table, int event, float value, ByteBuf alloc) {
    ProtocolUtils.writeVarInt(alloc, table.gameEvent());
    alloc.writeByte(event);
    alloc.writeFloat(value);
    return alloc;
  }

  /**
   * Whether a raw packet is a Player Chat message that carries a signature. The client records
   * exactly these in its "last seen" window, and the server tracks them as pending
   * acknowledgements, so seamless transfers count them to keep acknowledgements valid.
   *
   * @param buf     the raw packet, readerIndex at the packet id
   * @param table   the connection's packet id table
   * @param version the connection's protocol version
   * @return true for a signed Player Chat packet
   */
  public static boolean isSignedPlayerChat(ByteBuf buf, Table table, ProtocolVersion version) {
    if (peekVarInt(buf) != table.playerChat()) {
      return false;
    }
    try {
      final ByteBuf in = buf.duplicate();
      ProtocolUtils.readVarInt(in); // packet id
      if (version.noLessThan(MINECRAFT_1_21_5)) {
        ProtocolUtils.readVarInt(in); // global index
      }
      in.skipBytes(16); // sender UUID
      ProtocolUtils.readVarInt(in); // index
      return in.readBoolean(); // signature present
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * Reads the leading varint (packet id) of a raw packet without consuming it.
   *
   * @param buf the raw packet, readerIndex at the packet id
   * @return the packet id, or -1 if it could not be read within 3 bytes
   */
  public static int peekVarInt(ByteBuf buf) {
    final int readerIndex = buf.readerIndex();
    int result = 0;
    for (int i = 0; i < 3; i++) {
      if (buf.writerIndex() <= readerIndex + i) {
        return -1;
      }
      final byte read = buf.getByte(readerIndex + i);
      result |= (read & 0x7F) << (7 * i);
      if ((read & 0x80) == 0) {
        return result;
      }
    }
    return -1;
  }

  private static int varIntLength(int value) {
    return value < 0x80 ? 1 : value < 0x4000 ? 2 : 3;
  }
}
