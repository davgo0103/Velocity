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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.packet.config.KnownPacksPacket.KnownPack;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import org.junit.jupiter.api.Test;

class RegistryFingerprintTest {

  private static final ProtocolVersion V = ProtocolVersion.MINECRAFT_26_2;
  private static final List<KnownPack> CORE = List.of(new KnownPack("minecraft", "core", "26.2"));

  /** A registry data packet body: registry id, then entries (id + whether data follows). */
  private static ByteBuf registry(String id, String... entries) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeString(buf, id);
    ProtocolUtils.writeVarInt(buf, entries.length);
    for (String entry : entries) {
      ProtocolUtils.writeString(buf, entry);
      buf.writeBoolean(false);
    }
    return buf;
  }

  private static String fingerprint(List<KnownPack> packs, ByteBuf... registries) {
    final RegistryFingerprint fingerprint = new RegistryFingerprint();
    fingerprint.addKnownPacks(packs);
    for (ByteBuf registry : registries) {
      fingerprint.addRegistry(registry, V);
    }
    return fingerprint.finish().hash();
  }

  @Test
  void identicalRegistriesMatch() {
    assertEquals(
        fingerprint(CORE, registry("minecraft:worldgen/biome", "minecraft:plains")),
        fingerprint(CORE, registry("minecraft:worldgen/biome", "minecraft:plains")));
  }

  @Test
  void customEntriesDiffer() {
    assertNotEquals(
        fingerprint(CORE, registry("minecraft:worldgen/biome", "minecraft:plains")),
        fingerprint(CORE, registry("minecraft:worldgen/biome", "minecraft:plains",
            "earth:ash_veil")));
  }

  @Test
  void entryOrderMatters() {
    // Chunks refer to biomes by index: the same set in another order is not interchangeable.
    assertNotEquals(
        fingerprint(CORE, registry("minecraft:worldgen/biome", "a:x", "a:y")),
        fingerprint(CORE, registry("minecraft:worldgen/biome", "a:y", "a:x")));
  }

  @Test
  void knownPacksMatter() {
    // Entries taken from a known pack carry no data; the pack (version) itself must match.
    assertNotEquals(
        fingerprint(CORE, registry("minecraft:worldgen/biome", "minecraft:plains")),
        fingerprint(List.of(new KnownPack("minecraft", "core", "26.3")),
            registry("minecraft:worldgen/biome", "minecraft:plains")));
  }

  @Test
  void tagsMatter() {
    final Map<String, Map<String, int[]>> tags = new LinkedHashMap<>();
    tags.put("minecraft:worldgen/biome", Map.of("minecraft:is_overworld", new int[] {0, 1}));
    final RegistryFingerprint a = new RegistryFingerprint();
    a.addTags(tags);
    tags.put("minecraft:worldgen/biome", Map.of("minecraft:is_overworld", new int[] {0, 2}));
    final RegistryFingerprint b = new RegistryFingerprint();
    b.addTags(tags);
    assertNotEquals(a.finish().hash(), b.finish().hash());
  }

  @Test
  void tagOrderDoesNotMatter() {
    // Servers send tags in hash-map order, which differs between server processes.
    final Map<String, Map<String, int[]>> first = new LinkedHashMap<>();
    final Map<String, int[]> firstTags = new LinkedHashMap<>();
    firstTags.put("minecraft:a", new int[] {1, 2});
    firstTags.put("minecraft:b", new int[] {3});
    first.put("minecraft:worldgen/biome", firstTags);
    first.put("minecraft:block", Map.of("minecraft:c", new int[] {4}));

    final Map<String, Map<String, int[]>> second = new LinkedHashMap<>();
    second.put("minecraft:block", Map.of("minecraft:c", new int[] {4}));
    final Map<String, int[]> secondTags = new LinkedHashMap<>();
    secondTags.put("minecraft:b", new int[] {3});
    secondTags.put("minecraft:a", new int[] {2, 1});
    second.put("minecraft:worldgen/biome", secondTags);

    final RegistryFingerprint a = new RegistryFingerprint();
    a.addTags(first);
    final RegistryFingerprint b = new RegistryFingerprint();
    b.addTags(second);
    assertEquals(a.finish().hash(), b.finish().hash());
  }

  @Test
  void registrySendOrderDoesNotMatter() {
    assertEquals(
        fingerprint(CORE, registry("minecraft:worldgen/biome", "a:x"),
            registry("minecraft:dimension_type", "a:y")),
        fingerprint(CORE, registry("minecraft:dimension_type", "a:y"),
            registry("minecraft:worldgen/biome", "a:x")));
  }

  @Test
  void compoundKeyOrderDoesNotMatter() {
    final RegistryFingerprint a = new RegistryFingerprint();
    a.addRegistry(registryWithData("minecraft:worldgen/biome", "earth:ash_veil",
        CompoundBinaryTag.builder().putFloat("temperature", 0.5f).putString("fog", "x").build()),
        V);
    final RegistryFingerprint b = new RegistryFingerprint();
    b.addRegistry(registryWithData("minecraft:worldgen/biome", "earth:ash_veil",
        CompoundBinaryTag.builder().putString("fog", "x").putFloat("temperature", 0.5f).build()),
        V);
    assertEquals(a.finish().hash(), b.finish().hash());

    final RegistryFingerprint c = new RegistryFingerprint();
    c.addRegistry(registryWithData("minecraft:worldgen/biome", "earth:ash_veil",
        CompoundBinaryTag.builder().putString("fog", "y").putFloat("temperature", 0.5f).build()),
        V);
    assertNotEquals(a.finish().hash(), c.finish().hash());
  }

  private static ByteBuf registryWithData(String id, String entry, CompoundBinaryTag data) {
    final ByteBuf buf = Unpooled.buffer();
    ProtocolUtils.writeString(buf, id);
    ProtocolUtils.writeVarInt(buf, 1);
    ProtocolUtils.writeString(buf, entry);
    buf.writeBoolean(true);
    ProtocolUtils.writeBinaryTag(buf, V, data);
    return buf;
  }

  @Test
  void namesTheDifferingParts() {
    final RegistryFingerprint a = new RegistryFingerprint();
    a.addKnownPacks(CORE);
    a.addRegistry(registry("minecraft:worldgen/biome", "minecraft:plains"), V);
    a.addRegistry(registry("minecraft:dimension_type", "minecraft:overworld"), V);
    final RegistryFingerprint b = new RegistryFingerprint();
    b.addKnownPacks(CORE);
    b.addRegistry(registry("minecraft:worldgen/biome", "minecraft:plains", "earth:ash_veil"), V);
    b.addRegistry(registry("minecraft:dimension_type", "minecraft:overworld"), V);
    assertEquals(List.of("registry minecraft:worldgen/biome data",
            "registry minecraft:worldgen/biome order", "minecraft:worldgen/biome earth:ash_veil"),
        a.finish().differingParts(b.finish()));
  }

  @Test
  void reportsWhetherRegistriesWereSeen() {
    final RegistryFingerprint fingerprint = new RegistryFingerprint();
    fingerprint.addKnownPacks(CORE);
    assertFalse(fingerprint.hasRegistries());
    final ByteBuf body = registry("minecraft:dimension_type", "minecraft:overworld");
    fingerprint.addRegistry(body, V);
    assertTrue(fingerprint.hasRegistries());
    assertEquals(0, body.readerIndex()); // not consumed
  }
}
