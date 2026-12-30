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

import com.velocitypowered.api.event.player.PlayerClientLoadedWorldEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.proxy.VelocityServer;
import com.velocitypowered.proxy.config.VelocityConfiguration.SeamlessTransfersConfig;
import com.velocitypowered.proxy.connection.ConnectionTypes;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.MinecraftSessionHandler;
import com.velocitypowered.proxy.connection.client.ClientPlaySessionHandler;
import com.velocitypowered.proxy.connection.client.ConnectedPlayer;
import com.velocitypowered.proxy.connection.util.ConnectionMessages;
import com.velocitypowered.proxy.connection.util.ConnectionRequestResults;
import com.velocitypowered.proxy.connection.util.ConnectionRequestResults.Impl;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import com.velocitypowered.proxy.protocol.StateRegistry;
import com.velocitypowered.proxy.protocol.packet.JoinGamePacket;
import com.velocitypowered.proxy.protocol.packet.ServerboundPlayerLoadedPacket;
import com.velocitypowered.proxy.protocol.util.PluginMessageUtil;
import io.netty.buffer.ByteBuf;
import io.netty.util.ReferenceCountUtil;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Orchestrates a seamless (PLAY-state) transfer between two backend servers that share the same
 * world template and synchronized player data. Instead of the regular {@code CONFIG}-state switch,
 * which resets the client and shows a loading screen, the proxy answers the target server's
 * configuration phase itself, buffers its initial packets, and swaps the backend without sending
 * the client any world-switch packet — so the client keeps its rendered world. The target's
 * "start waiting for chunks" event is suppressed for same-world joins, since the client already
 * has the shared world loaded (see {@link SeamlessPacketIds#isLevelLoadStartEvent}).
 *
 * <p>State machine: {@code PREPARING} (target logging in / configuring) → {@code BUFFERING}
 * (target in PLAY, snapshot packets accumulating) → {@code COMMITTING} → {@code LIVE}. Any error
 * before {@code COMMITTING} aborts the attempt and leaves the player untouched on the source
 * server.</p>
 *
 * <p>All methods must be called on the player's event loop; the client connection and every
 * backend connection of a player share the same loop.</p>
 */
public final class SeamlessSwitchController {

  private static final Logger logger = LogManager.getLogger(SeamlessSwitchController.class);

  /**
   * Servers found to enforce secure chat (lower-case names). The client only sends its chat
   * session after a JoinGame, which a hot-swap never sends, so such a server would reject the
   * player's first chat message; transfers to it use the regular switch until the proxy restarts.
   */
  private static final Set<String> SECURE_CHAT_SERVERS = ConcurrentHashMap.newKeySet();
  // Last registry fingerprint seen per "server|protocol", from any configuration phase.
  private static final Map<String, RegistryFingerprint.Result> REGISTRY_FINGERPRINTS =
      new ConcurrentHashMap<>();
  private static final Set<String> REGISTRY_MISMATCH_LOGGED = ConcurrentHashMap.newKeySet();

  /**
   * The state of a seamless switch attempt.
   */
  public enum State {
    /** The target server is still logging in or being configured by the proxy. */
    PREPARING,
    /** The target server is in PLAY; its snapshot packets are being buffered. */
    BUFFERING,
    /** The snapshot is being applied to the client. */
    COMMITTING,
    /** The switch completed; the controller is defunct. */
    LIVE,
    /** The attempt was aborted or downgraded; the controller is defunct. */
    ABORTED
  }

  private final VelocityServer server;
  private final ConnectedPlayer player;
  private final VelocityServerConnection source;
  private final VelocityServerConnection target;
  private final CompletableFuture<Impl> resultFuture;
  private final SeamlessTransfersConfig config;
  private final SeamlessPacketIds.Table ids;

  private State state = State.PREPARING;
  private final ArrayDeque<Object> buffer = new ArrayDeque<>();
  private @Nullable JoinGamePacket targetJoinGame;
  private @Nullable ScheduledFuture<?> prepareTimeoutTask;
  private @Nullable ScheduledFuture<?> commitTimeoutTask;
  private @Nullable ScheduledFuture<?> graceCheckTask;

  // Instrumentation, logged on commit.
  private final long prepareStartNanos = System.nanoTime();
  private long joinGameNanos;
  private long lastChunkPacketNanos;
  private int bufferedTargetPackets;
  private int chunkSizedPacketsSeen;
  private int droppedSourcePackets;
  private int suppressedLoadScreenEvents;
  private boolean worldChangeSeen;

  /**
   * Creates a controller for one seamless switch attempt.
   *
   * @param server       the proxy instance
   * @param player       the player switching servers
   * @param target       the in-flight connection to the target server
   * @param resultFuture the connection request future to complete
   */
  public SeamlessSwitchController(VelocityServer server, ConnectedPlayer player,
      VelocityServerConnection target, CompletableFuture<Impl> resultFuture) {
    this.server = server;
    this.player = player;
    this.source = player.getSeamlessSource();
    this.target = target;
    this.resultFuture = resultFuture;
    this.config = server.getConfiguration().getSeamlessTransfersConfig();
    // Non-null: isEligible() only admits versions present in the table.
    this.ids = Objects.requireNonNull(SeamlessPacketIds.forVersion(player.getProtocolVersion()));
    this.prepareTimeoutTask = player.getConnection().eventLoop().schedule(this::onPrepareTimeout,
        config.prepareTimeoutMs(), TimeUnit.MILLISECONDS);
  }

  /**
   * Checks whether a connection attempt may use the seamless path.
   *
   * @param server the proxy instance
   * @param player the player switching servers
   * @param target the in-flight connection to the target server
   * @return true if a seamless switch should be attempted
   */
  public static boolean isEligible(VelocityServer server, ConnectedPlayer player,
      VelocityServerConnection target) {
    final SeamlessTransfersConfig config = server.getConfiguration().getSeamlessTransfersConfig();
    if (!config.enabled() || target.isSeamlessDisallowed()) {
      return false;
    }
    if (player.getProtocolVersion().lessThan(ProtocolVersion.MINECRAFT_1_20_2)) {
      // Older clients do not use the configuration state, so the config-reset flicker this
      // avoids does not exist there; the regular fast switch is already smooth.
      return false;
    }
    if (!SeamlessPacketIds.isSupported(player.getProtocolVersion())) {
      // Packet ids unknown for this version: use the regular switch rather than guess.
      return false;
    }
    if (SECURE_CHAT_SERVERS.contains(target.getServerInfo().getName().toLowerCase(Locale.ROOT))) {
      return false;
    }
    final RegistryFingerprint.Result clientRegistries = player.getRegistryFingerprint();
    if (clientRegistries == null) {
      // Unknown client registries: nothing to compare the target with.
      return false;
    }
    final RegistryFingerprint.Result targetRegistries = REGISTRY_FINGERPRINTS.get(
        fingerprintKey(target.getServerInfo().getName(), player.getProtocolVersion()));
    if (targetRegistries != null && !targetRegistries.matches(clientRegistries)) {
      // Known to differ from a previous connection: skip the seamless attempt (and its extra
      // backend login) right away. Unknown targets are checked during their configuration phase.
      return false;
    }
    if (player.getConnection().getType() != ConnectionTypes.VANILLA) {
      // Modded clients may not tolerate the backend swap without a full client reset.
      return false;
    }
    if (player.getSeamlessSwitchController() != null) {
      return false;
    }
    final VelocityServerConnection current = player.getSeamlessSource();
    if (current == null || !current.hasCompletedJoin()) {
      return false;
    }
    if (current.getSeamlessIds() == null) {
      // Connected before its server took part (a configuration reload): nothing of what it has
      // put on the client was noted, so there is nothing to clean up with.
      return false;
    }
    if (player.getConnection().pendingConfigurationSwitch) {
      return false; // the client is on its way out of PLAY already
    }
    return config.inSameGroup(current.getServerInfo().getName(),
        target.getServerInfo().getName());
  }

  public State getState() {
    return state;
  }

  public VelocityServerConnection getTarget() {
    return target;
  }

  public SeamlessTransfersConfig getConfig() {
    return config;
  }

  /**
   * Called when the target server sends its JoinGame packet: the configuration phase is over and
   * the snapshot buffering begins.
   *
   * @param joinGame the target server's JoinGame packet
   */
  void onTargetJoinGame(JoinGamePacket joinGame) {
    if (state != State.PREPARING) {
      return;
    }
    if (joinGame.getEnforcesSecureChat()) {
      retryAsSecureChatSwitch();
      return;
    }
    final SeamlessWorld clientWorld = player.getClientWorld();
    final SeamlessWorld targetWorld = SeamlessWorld.of(joinGame, player.getProtocolVersion());
    if (clientWorld != null && targetWorld != null && clientWorld.key().equals(targetWorld.key())
        && !clientWorld.type().equals(targetWorld.type())) {
      // The client only builds a new level for a world of another name.
      retryAsRegularSwitch("its world " + targetWorld.key() + " is of another dimension type");
      return;
    }
    this.targetJoinGame = joinGame;
    this.state = State.BUFFERING;
    this.joinGameNanos = System.nanoTime();
    this.lastChunkPacketNanos = joinGameNanos;
    cancel(prepareTimeoutTask);
    prepareTimeoutTask = null;
    this.commitTimeoutTask = player.getConnection().eventLoop().schedule(
        () -> commit("timeout"), config.commitTimeoutMs(), TimeUnit.MILLISECONDS);
    scheduleGraceCheck(config.commitGraceMs());
    registerChannels();
  }

  /**
   * Tells the target which plugin channels the proxy and the client listen on, as the regular
   * switch does when the JoinGame arrives. A backend drops what a plugin sends on a channel the
   * player has not registered, and plugins like to send right after the join; what they send
   * while the snapshot is buffered is handled at the commit. (It is all sent again there, for
   * channels registered in between; a second registration changes nothing.)
   */
  private void registerChannels() {
    final MinecraftConnection smc = target.ensureConnected();
    final ProtocolVersion version = smc.getProtocolVersion();
    if (server.getConfiguration().isBungeePluginChannelEnabled()) {
      smc.delayedWrite(PluginMessageUtil.constructChannelsPacket(version,
          List.of(BungeeCordMessageResponder.getBungeeCordChannel(version))));
    }
    final Collection<ChannelIdentifier> channels =
        server.getChannelRegistrar().getChannelsForProtocol(version);
    if (!channels.isEmpty()) {
      smc.delayedWrite(PluginMessageUtil.constructChannelsPacket(version, channels));
    }
    if (!player.getClientsideChannels().isEmpty()) {
      smc.delayedWrite(PluginMessageUtil.constructChannelsPacket(version,
          player.getClientsideChannels()));
    }
    smc.flush();
  }

  /**
   * Remembers the registry fingerprint a server synchronized in a configuration phase.
   *
   * @param serverName the server
   * @param version    the protocol version of the connection (registries differ per version)
   * @param fingerprint the fingerprint
   */
  static void rememberRegistryFingerprint(String serverName, ProtocolVersion version,
      RegistryFingerprint.Result fingerprint) {
    REGISTRY_FINGERPRINTS.put(fingerprintKey(serverName, version), fingerprint);
  }

  private static String fingerprintKey(String serverName, ProtocolVersion version) {
    return serverName.toLowerCase(Locale.ROOT) + '|' + version.getProtocol();
  }

  /**
   * Gives up on the seamless path for a target that enforces secure chat and connects to it
   * again through the regular switch, completing the original connection request with that
   * attempt's result — the player only notices the usual loading screen.
   */
  private void retryAsSecureChatSwitch() {
    final String name = target.getServerInfo().getName();
    if (SECURE_CHAT_SERVERS.add(name.toLowerCase(Locale.ROOT))) {
      logger.warn("Seamless transfers to {} are disabled until the proxy restarts: it enforces "
          + "secure chat (enforce-secure-profile=true). A hot-swap sends the client no JoinGame, "
          + "so the client never sends its chat session to {} and could not chat there. Set "
          + "enforce-secure-profile=false on {} to use seamless transfers.", name, name, name);
    }
    retryAsRegularSwitch(null);
  }

  /**
   * Abandons the seamless attempt during the target's configuration phase and connects to the
   * target again through the regular switch (the client gets the loading screen and the
   * target's full configuration, registries included).
   *
   * @param reason why, logged once per source/target pair; null to not log
   */
  void retryAsRegularSwitch(@Nullable String reason) {
    if (state != State.PREPARING) {
      return;
    }
    if (reason != null) {
      final String pair = (source != null ? source.getServerInfo().getName() : "?") + " -> "
          + target.getServerInfo().getName();
      if (REGISTRY_MISMATCH_LOGGED.add(pair.toLowerCase(Locale.ROOT))) {
        logger.info("Seamless transfer {} uses a regular switch: {}", pair, reason);
      } else if (config.verbose()) {
        logger.info("Seamless transfer for {} ({}) uses a regular switch: {}",
            player.getUsername(), pair, reason);
      }
    }
    state = State.ABORTED;
    cancel(prepareTimeoutTask);
    cancel(commitTimeoutTask);
    cancel(graceCheckTask);
    releaseBuffer();
    player.clearSeamlessSwitchController(this);
    target.disconnect();

    final VelocityServerConnection retry = new VelocityServerConnection(target.getServer(),
        source != null ? source.getServer() : null, player, server);
    retry.disallowSeamless();
    if (!player.replaceConnectionInFlight(target, retry)) {
      resultFuture.complete(ConnectionRequestResults.forDisconnect(
          ConnectionMessages.INTERNAL_SERVER_CONNECTION_ERROR, target.getServer()));
      return;
    }
    retry.connect().whenComplete((result, exc) -> {
      // Hand the in-flight slot back so the original request's bookkeeping can clear it (on
      // success the regular flow has already cleared it).
      player.replaceConnectionInFlight(retry, target);
      if (exc != null) {
        resultFuture.completeExceptionally(exc);
      } else {
        resultFuture.complete(result);
      }
    });
  }

  /**
   * Buffers a decoded packet from the target server.
   *
   * @param packet the packet to buffer
   */
  void bufferPacket(MinecraftPacket packet) {
    if (state != State.BUFFERING && state != State.COMMITTING) {
      return;
    }
    // COMMITTING still buffers: packets decoded between the commit decision and the snapshot
    // flush would otherwise be lost. The flush drains the buffer after the connect event, so
    // late additions are included. (Respawn detection happens in bufferUnknown: Velocity
    // registers RespawnPacket encode-only, so a backend Respawn always arrives opaque.)
    ReferenceCountUtil.retain(packet);
    buffer.add(packet);
    bufferedTargetPackets++;
  }

  /**
   * Buffers an opaque (unparsed) packet from the target server and feeds the snapshot-completion
   * detection.
   *
   * @param buf the raw packet, including its packet id
   */
  void bufferUnknown(ByteBuf buf) {
    if (state != State.BUFFERING && state != State.COMMITTING) {
      return;
    }
    final int packetId = SeamlessPacketIds.peekVarInt(buf);
    if (packetId == ids.respawn()) {
      // A genuine world change inside the target's join sequence (Velocity registers Respawn
      // encode-only, so it arrives opaque and must be recognized by id). The client will
      // rebuild its level when this is flushed, so the "start waiting for chunks" events are
      // needed after all — stop suppressing them for this transfer.
      worldChangeSeen = true;
    }
    buffer.add(buf.retain());
    bufferedTargetPackets++;
    if (state != State.BUFFERING) {
      return; // already committing; just collect for the flush
    }
    // Vanilla servers end each batch of initial chunks with "Chunk Batch Finished"; the client's
    // surroundings are then in the buffer.
    if (packetId == ids.chunkBatchFinished()) {
      commit("chunk-batch");
      return;
    }
    // Paper-based servers (Moonrise chunk system) stream join chunks without that marker, so the
    // size heuristic does the work there: chunk data is far larger than steady tick traffic.
    if (buf.readableBytes() >= config.chunkPacketMinBytes()) {
      chunkSizedPacketsSeen++;
      lastChunkPacketNanos = System.nanoTime();
      if (config.commitChunkPackets() > 0
          && chunkSizedPacketsSeen >= config.commitChunkPackets()) {
        commit("chunks");
      }
    }
  }

  private void scheduleGraceCheck(long delayMs) {
    graceCheckTask = player.getConnection().eventLoop().schedule(this::graceCheck,
        delayMs, TimeUnit.MILLISECONDS);
  }

  private void graceCheck() {
    if (state != State.BUFFERING) {
      return;
    }
    // A live server never goes fully quiet (time updates and entity movement arrive every tick),
    // so the quiet window only considers chunk-sized packets: once the initial chunk burst stops
    // for commitGraceMs, the snapshot is as complete as it will get.
    final long chunkQuietMs =
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastChunkPacketNanos);
    if (chunkSizedPacketsSeen > 0 && chunkQuietMs >= config.commitGraceMs()) {
      commit("grace");
    } else {
      scheduleGraceCheck(Math.max(config.commitGraceMs() - chunkQuietMs, 20));
    }
  }

  /** Called by the discard handler installed on the source connection during the swap window. */
  void onSourcePacketDropped() {
    droppedSourcePackets++;
  }

  private void onPrepareTimeout() {
    if (state == State.PREPARING) {
      abort(ConnectionRequestResults.forDisconnect(
          ConnectionMessages.INTERNAL_SERVER_CONNECTION_ERROR, target.getServer()), null);
      logger.warn("Seamless transfer for {} to {} timed out during prepare; the player stays on "
          + "the current server", player.getUsername(), target.getServerInfo().getName());
    }
  }

  /**
   * Applies the buffered snapshot to the client: freezes the source connection, fires the connect
   * events and flushes the buffered target packets to the client.
   *
   * @param trigger what caused the commit (for logging)
   */
  private void commit(String trigger) {
    if (state != State.BUFFERING || targetJoinGame == null) {
      return;
    }
    if (player.getConnection().pendingConfigurationSwitch) {
      // The client is leaving PLAY for another server; nothing of this one may reach it now.
      abandon();
      return;
    }
    state = State.COMMITTING;
    cancel(commitTimeoutTask);
    cancel(graceCheckTask);
    commitTimeoutTask = null;
    graceCheckTask = null;

    final long commitStartNanos = System.nanoTime();
    final MinecraftConnection smc = target.ensureConnected();
    smc.setAutoReading(false);

    // Freeze the source: stop reading and discard anything already decoded. The old world is
    // about to be replaced; forwarding more source packets would corrupt the swapped state.
    final MinecraftConnection sourceMc = source != null ? source.getConnection() : null;
    if (sourceMc != null && !sourceMc.isClosed()) {
      sourceMc.setAutoReading(false);
      sourceMc.setActiveSessionHandler(sourceMc.getState(),
          new SeamlessDiscardSessionHandler(this, source));
    }

    server.getEventManager()
        .fire(new ServerConnectedEvent(player, target.getServer(),
            source != null ? source.getServer() : null))
        .thenRunAsync(() -> {
          if (!target.isActive() || !(player.getConnection()
              .getActiveSessionHandler() instanceof ClientPlaySessionHandler playHandler)) {
            // The swap window cannot be rolled back: the source connection is already frozen
            // and discarding. Fail cleanly instead of leaving the player in a zombie state.
            abort(ConnectionRequestResults.forDisconnect(
                ConnectionMessages.INTERNAL_SERVER_CONNECTION_ERROR, target.getServer()), null);
            player.disconnect(ConnectionMessages.INTERNAL_SERVER_CONNECTION_ERROR);
            return;
          }

          // Only now is it certain which world the client has: the source could still send it
          // elsewhere while the target was buffering.
          final SeamlessWorld clientWorld = player.getClientWorld();
          final SeamlessWorld targetWorld =
              SeamlessWorld.of(targetJoinGame, player.getProtocolVersion());
          final boolean reload = clientWorld == null || targetWorld == null
              || !clientWorld.key().equals(targetWorld.key())
              || (source != null && source.getLeftovers().isOwnPlayerDead());
          if (reload) {
            worldChangeSeen = true;
          } else {
            dropLoadScreenEvents();
          }
          final List<MinecraftPacket> handledByProxy =
              playHandler.doSeamlessSwitch(targetJoinGame, target, buffer, reload);

          // The backend may emit further "start waiting for chunks" events late in its join
          // sequence (e.g. a sync plugin's delayed teleport); keep dropping them on the live
          // path long enough to cover the whole join. Skipped entirely when the join sequence
          // contained a Respawn (genuine world change — the client reloads and needs the
          // events); a live Respawn also cancels the window immediately.
          if (!worldChangeSeen) {
            target.setSuppressLoadScreenUntilNanos(
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
          }

          // Resume normal packet dispatch on the target: from here it is a fully live backend.
          smc.interceptingPackets = false;
          final BackendPlaySessionHandler targetHandler =
              new BackendPlaySessionHandler(server, target);
          smc.setActiveSessionHandler(StateRegistry.PLAY, targetHandler);
          player.setConnectedServer(target);
          if (source != null) {
            source.disconnect();
          }

          // The client never rebuilds its level on a hot-swap, so it will not send the "player
          // loaded" packet a 1.21.4+ backend waits for before processing movement (otherwise the
          // player stays frozen until the server's ~3s timeout). Report the load on the client's
          // behalf and keep the proxy's own loaded state/event in sync. Skipped when the join
          // contained a genuine Respawn: the client really reloads and reports it itself.
          if (!worldChangeSeen
              && player.getProtocolVersion().noLessThan(ProtocolVersion.MINECRAFT_1_21_4)) {
            smc.write(ServerboundPlayerLoadedPacket.INSTANCE);
            target.setClientLoaded(true);
            server.getEventManager().fireAndForget(new PlayerClientLoadedWorldEvent(player));
          }
          // Tell the target what the client has long said and will not say again: that it
          // sprints, which keys it holds, that it glides.
          final int backendId = targetJoinGame.getEntityId();
          player.getSeamlessInput().hotSwapped(smc, ids, backendId, !worldChangeSeen
              || player.getProtocolVersion().lessThan(ProtocolVersion.MINECRAFT_1_21_4));
          // And once more a moment later: a data plugin on the target may hold the player
          // locked, and drop what he sends, until the source has saved him.
          smc.eventLoop().schedule(() -> {
            if (player.getConnectedServer() == target && target.isActive()
                && !player.getSeamlessInput().awaitsLoaded()) {
              player.getSeamlessInput().tell(smc, ids, backendId);
            }
          }, 1, TimeUnit.SECONDS);
          smc.setAutoReading(true);

          state = State.LIVE;
          player.clearSeamlessSwitchController(this);
          // What the proxy handles itself goes through the live handler now, exactly as if the
          // target had sent it a moment later.
          for (MinecraftPacket packet : handledByProxy) {
            try {
              if (!packet.handle(targetHandler)) {
                targetHandler.handleGeneric(packet);
              }
            } catch (RuntimeException e) {
              logger.error("Unable to handle {} from the join sequence of {} for {}", packet,
                  target.getServerInfo().getName(), player.getUsername(), e);
            } finally {
              ReferenceCountUtil.release(packet);
            }
          }
          server.getEventManager().fireAndForget(new ServerPostConnectEvent(player,
              source != null ? source.getServer() : null));
          resultFuture.complete(ConnectionRequestResults.successful(target.getServer()));

          if (config.verbose()) {
            final long now = System.nanoTime();
            logger.info("Seamless transfer for {} -> {} committed ({}): prepare={}ms, "
                    + "buffer={}ms, commit={}ms, bufferedTargetPackets={}, chunkSizedPackets={}, "
                    + "suppressedLoadScreenEvents={}, worldChange={}, droppedSourcePackets={}",
                player.getUsername(), target.getServerInfo().getName(), trigger,
                TimeUnit.NANOSECONDS.toMillis(joinGameNanos - prepareStartNanos),
                TimeUnit.NANOSECONDS.toMillis(commitStartNanos - joinGameNanos),
                TimeUnit.NANOSECONDS.toMillis(now - commitStartNanos),
                bufferedTargetPackets, chunkSizedPacketsSeen, suppressedLoadScreenEvents,
                worldChangeSeen, droppedSourcePackets);
          }
        }, smc.eventLoop()).exceptionally(exc -> {
          logger.error("Unable to seamlessly switch to new server {} for {}",
              target.getServerInfo().getName(), player.getUsername(), exc);
          player.disconnect(ConnectionMessages.INTERNAL_SERVER_CONNECTION_ERROR);
          resultFuture.completeExceptionally(exc);
          return null;
        });
  }

  /**
   * Aborts the attempt before the commit: the buffered snapshot is released, the target
   * connection is closed and the player stays untouched on the source server.
   *
   * @param result the result to complete the connection request with, or null when {@code cause}
   *               is set
   * @param cause  optional exceptional completion
   */
  void abort(@Nullable Impl result, @Nullable Throwable cause) {
    if (state == State.LIVE || state == State.ABORTED) {
      return;
    }
    state = State.ABORTED;
    cancel(prepareTimeoutTask);
    cancel(commitTimeoutTask);
    cancel(graceCheckTask);
    releaseBuffer();
    player.clearSeamlessSwitchController(this);
    target.disconnect();
    if (cause != null) {
      resultFuture.completeExceptionally(cause);
    } else if (result != null) {
      resultFuture.complete(result);
    } else {
      resultFuture.complete(ConnectionRequestResults.forDisconnect(
          ConnectionMessages.INTERNAL_SERVER_CONNECTION_ERROR, target.getServer()));
    }
  }

  /**
   * Gives the attempt up because the client is leaving PLAY for another reason (a regular switch
   * after a kick, a reconfiguration). The request counts as cancelled, not as a failed
   * connection: nobody is to be told that the target could not be reached.
   */
  public void abandon() {
    abort(ConnectionRequestResults.plainResult(ConnectionRequestBuilder.Status.CONNECTION_CANCELLED,
        target.getServer()), null);
  }

  /**
   * Marks the attempt as downgraded to a regular configuration-state switch. Unlike
   * {@link #abort}, the target connection and result future remain in use by the regular
   * switching flow.
   */
  void markDowngraded() {
    if (state == State.LIVE || state == State.ABORTED) {
      return;
    }
    state = State.ABORTED;
    cancel(prepareTimeoutTask);
    cancel(commitTimeoutTask);
    cancel(graceCheckTask);
    releaseBuffer();
    player.clearSeamlessSwitchController(this);
  }

  /**
   * Takes the "start waiting for chunks" events out of the snapshot of a same-world transfer:
   * on clients up to 1.21.1 each opens the "loading terrain" screen although the world is
   * loaded, an intermittent one-frame flash. {@link BackendPlaySessionHandler} keeps dropping
   * stragglers for a while after the commit. From a Respawn in the join sequence on they stay
   * (a world change after all; the client really reloads and waits for the event).
   */
  private void dropLoadScreenEvents() {
    final Iterator<Object> packets = buffer.iterator();
    while (packets.hasNext()) {
      if (packets.next() instanceof ByteBuf buf) {
        if (SeamlessPacketIds.peekVarInt(buf) == ids.respawn()) {
          return;
        }
        if (SeamlessPacketIds.isLevelLoadStartEvent(buf, ids)) {
          packets.remove();
          buf.release();
          suppressedLoadScreenEvents++;
        }
      }
    }
  }

  private void releaseBuffer() {
    Object msg;
    while ((msg = buffer.poll()) != null) {
      ReferenceCountUtil.release(msg);
    }
  }

  private static void cancel(@Nullable ScheduledFuture<?> task) {
    if (task != null) {
      task.cancel(false);
    }
  }

  /**
   * Discards (and counts) everything still arriving from the source server during and after the
   * swap window. Installed right before the snapshot is applied; the source connection is
   * disconnected moments later.
   */
  private static final class SeamlessDiscardSessionHandler implements MinecraftSessionHandler {

    private final SeamlessSwitchController controller;
    private final VelocityServerConnection source;

    SeamlessDiscardSessionHandler(SeamlessSwitchController controller,
        VelocityServerConnection source) {
      this.controller = controller;
      this.source = source;
    }

    @Override
    public void activated() {
      // Intercept before handle(), so any decoded packet still in flight from the frozen source
      // (e.g. a plugin-hooked packet expecting a BackendPlaySessionHandler) is dropped rather
      // than dispatched.
      final MinecraftConnection conn = source.getConnection();
      if (conn != null) {
        conn.interceptingPackets = true;
      }
    }

    @Override
    public boolean intercept(MinecraftPacket packet) {
      controller.onSourcePacketDropped();
      return true;
    }

    @Override
    public void handleUnknown(ByteBuf buf) {
      controller.onSourcePacketDropped();
    }

    @Override
    public void disconnected() {
      source.getServer().removePlayer(source.getPlayer());
    }
  }
}
