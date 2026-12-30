#!/usr/bin/env python3
"""Generates the packet id table of SeamlessPacketIds from ViaVersion's packet enums.

ViaVersion declares every protocol's packets as an enum whose ordinal is the packet id
(ClientboundPackets1_21_5, ServerboundPackets26_1, ...); a new enum only appears when the ids
change, so a Velocity version uses the newest enum at or below it.

Usage:
  git clone --depth 1 --filter=blob:none --sparse https://github.com/ViaVersion/ViaVersion.git vv
  git -C vv sparse-checkout set --no-cone '**/ClientboundPackets*.java' '**/ServerboundPackets*.java'
  python3 scripts/seamless-packet-ids.py vv

Paste the output between the GENERATED markers in SeamlessPacketIds.java. To support a new
Minecraft version, append it to VERSIONS (Velocity's ProtocolVersion suffix) and regenerate;
SeamlessPacketIdsTest fails the build while a supported version is missing from the table.
"""
import pathlib
import re
import sys

VERSIONS = ["1_20_2", "1_20_3", "1_20_5", "1_21", "1_21_2", "1_21_4", "1_21_5", "1_21_6",
            "1_21_7", "1_21_9", "1_21_11", "26_1", "26_2", "26_3", "26_4", "26_4_1"]

# Clientbound packets with a dedicated column, in record component order.
CLIENTBOUND_NAMED = ["ADD_ENTITY", "ADD_EXPERIENCE_ORB", "REMOVE_ENTITIES", "CHUNK_BATCH_FINISHED",
                     "GAME_EVENT", "PLAYER_CHAT", "ENTITY_EVENT", "SET_ENTITY_LINK",
                     "TAKE_ITEM_ENTITY", "SET_PASSENGERS"]
# Clientbound packets whose first field is a VarInt entity id.
CLIENTBOUND_LEADING_ID = ["ADD_ENTITY", "ADD_EXPERIENCE_ORB", "SET_ENTITY_DATA",
                          "UPDATE_ATTRIBUTES", "UPDATE_MOB_EFFECT", "REMOVE_MOB_EFFECT",
                          "SET_ENTITY_MOTION", "HURT_ANIMATION", "DAMAGE_EVENT",
                          "PLAYER_COMBAT_KILL", "SET_CAMERA", "MOVE_ENTITY_POS",
                          "MOVE_ENTITY_POS_ROT", "MOVE_ENTITY_ROT", "ROTATE_HEAD",
                          "TELEPORT_ENTITY", "ENTITY_POSITION_SYNC", "SET_EQUIPMENT",
                          "ADD_ENTITY_MOTION", "ANIMATE", "SWING_ANIMATION"]
# Serverbound packets whose first field is a VarInt entity id.
SERVERBOUND_LEADING_ID = ["INTERACT", "ATTACK", "PLAYER_COMMAND", "PICK_ITEM_FROM_ENTITY"]
# More packets with a dedicated column, in the order of SeamlessPacketIds.table(); -1 where a
# version has none. "A|B" is a packet that was renamed.
CLIENTBOUND_OTHER = ["SET_ENTITY_DATA", "SET_OBJECTIVE", "OPEN_SCREEN",
                     "HORSE_SCREEN_OPEN|MOUNT_SCREEN_OPEN", "CONTAINER_CLOSE", "CLEAR_DIALOG",
                     "CUSTOM_CHAT_COMPLETIONS", "SET_CAMERA", "PLAYER_COMBAT_KILL"]
SERVERBOUND_OTHER = ["SPECTATE_ENTITY|SPECTATOR_ACTION", "CONTAINER_CLOSE", "PLAYER_COMMAND",
                     "PLAYER_INPUT", "PLAYER_LOADED", "ACCEPT_TELEPORTATION", "MOVE_PLAYER_POS",
                     "MOVE_PLAYER_POS_ROT", "MOVE_PLAYER_ROT", "MOVE_PLAYER_STATUS_ONLY"]
# Names that meant another packet before this version (PLAYER_INPUT steered a vehicle).
SINCE = {"PLAYER_INPUT": "1_21_2"}


def load(root, kind, version):
    path = next(root.rglob(f"{kind}Packets{version}.java"), None)
    if path is None:
        return None
    body = path.read_text(encoding="utf-8")
    body = re.sub(r"/\*.*?\*/", "", body, flags=re.S)
    body = re.sub(r"//[^\n]*", "", body)
    constants = re.search(r"enum\s+\w+[^{]*\{(.*?);", body, re.S).group(1)
    names = [name.strip() for name in constants.split(",") if name.strip()]
    return {name: ordinal for ordinal, name in enumerate(names)}


def hex_id(table, name, version=None):
    if version is not None and name in SINCE \
            and VERSIONS.index(version) < VERSIONS.index(SINCE[name]):
        return "-1"
    for alias in name.split("|"):
        if alias in table:
            return "0x%02X" % table[alias]
    return "-1"


def columns(table, names, version):
    cells = [hex_id(table, name, version) for name in names]
    lines = [", ".join(cells[i:i + 9]) for i in range(0, len(cells), 9)]
    return "ids(" + ",\n            ".join(lines) + ")"


def ids(table, names):
    present = [hex_id(table, name) for name in names if name in table]
    lines = [", ".join(present[i:i + 9]) for i in range(0, len(present), 9)]
    return "ids(" + ",\n            ".join(lines) + ")"


def main():
    root = pathlib.Path(sys.argv[1])
    clientbound = serverbound = None
    for version in VERSIONS:
        clientbound = load(root, "Clientbound", version) or clientbound
        serverbound = load(root, "Serverbound", version) or serverbound
        named = ", ".join(hex_id(clientbound, name) for name in CLIENTBOUND_NAMED)
        print(f"    table(MINECRAFT_{version}, {named},")
        print(f"        {ids(clientbound, CLIENTBOUND_LEADING_ID)},")
        print(f"        {ids(serverbound, SERVERBOUND_LEADING_ID)},")
        print(f"        {columns(clientbound, CLIENTBOUND_OTHER, version)},")
        print(f"        {columns(serverbound, SERVERBOUND_OTHER, version)});")


if __name__ == "__main__":
    main()
