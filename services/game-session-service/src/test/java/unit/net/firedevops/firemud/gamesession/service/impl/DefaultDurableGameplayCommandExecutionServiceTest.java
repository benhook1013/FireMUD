package net.firedevops.firemud.gamesession.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Optional;
import net.firedevops.firemud.entitymanagement.v1.ApplyActorConditionResponse;
import net.firedevops.firemud.entitymanagement.v1.DropItemToRoomResponse;
import net.firedevops.firemud.entitymanagement.v1.ListRoomGroundInventoryResponse;
import net.firedevops.firemud.entitymanagement.v1.QueryInventoryResponse;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.command.text.ActionStateCommandHandler;
import net.firedevops.firemud.gamesession.command.text.ActionStateCommandHandlingResult;
import net.firedevops.firemud.gamesession.command.text.AdmittedTextCommandRegistryResolver;
import net.firedevops.firemud.gamesession.command.text.AfkCommandHandler;
import net.firedevops.firemud.gamesession.command.text.BuiltInTextCommandMetadataResolvers;
import net.firedevops.firemud.gamesession.command.text.CommunicationCommandHandler;
import net.firedevops.firemud.gamesession.command.text.ContainerCommandHandler;
import net.firedevops.firemud.gamesession.command.text.EquipmentCommandHandler;
import net.firedevops.firemud.gamesession.command.text.InventoryCommandHandler;
import net.firedevops.firemud.gamesession.command.text.ItemCommandHandler;
import net.firedevops.firemud.gamesession.command.text.MoveCommandHandler;
import net.firedevops.firemud.gamesession.command.text.PreparedMoveCommandResult;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandActionCategory;
import net.firedevops.firemud.gamesession.command.text.TextCommandActionTag;
import net.firedevops.firemud.gamesession.command.text.TextCommandDispatchGroup;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpretationResult;
import net.firedevops.firemud.gamesession.command.text.TextCommandMetadataResolver;
import net.firedevops.firemud.gamesession.command.text.TextCommandParser;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.dto.CommandEnqueueResult;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.entity.TickEffect;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.gamesession.repository.TickEffectRepository;
import net.firedevops.firemud.gamesession.service.DurableGameplayCommandExecutionService.DurableGameplayCommandExecutionResult;
import net.firedevops.firemud.gamesession.service.DurableGameplayReplayService;
import net.firedevops.firemud.gamesession.service.MovementEffectIdempotencyService;
import net.firedevops.firemud.gamesession.service.MovementEffectIdempotencyService.MoveEffectApplyResult;
import net.firedevops.firemud.gamesession.service.MovementEffectIdempotencyService.MoveEffectApplyStatus;
import net.firedevops.firemud.gamesession.service.PlayerOutputDeliveryService;
import net.firedevops.firemud.gamesession.service.ScriptEventPublisher;
import net.firedevops.firemud.gamesession.service.SessionAuthenticationService;
import net.firedevops.firemud.gamesession.service.SessionContext;
import net.firedevops.firemud.gamesession.test.GameplayCommandTestFixtures;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

class DefaultDurableGameplayCommandExecutionServiceTest {
  private final TextCommandParser parser = Mockito.mock(TextCommandParser.class);
  private final SessionAuthenticationService sessionAuthenticationService =
      Mockito.mock(SessionAuthenticationService.class);
  private final MoveCommandHandler moveCommandHandler = Mockito.mock(MoveCommandHandler.class);
  private final ItemCommandHandler itemCommandHandler = Mockito.mock(ItemCommandHandler.class);
  private final CommunicationCommandHandler communicationCommandHandler =
      Mockito.mock(CommunicationCommandHandler.class);
  private final AfkCommandHandler afkCommandHandler = Mockito.mock(AfkCommandHandler.class);
  private final ActionStateCommandHandler actionStateCommandHandler =
      Mockito.mock(ActionStateCommandHandler.class);
  private final DurableGameplayReplayService durableGameplayReplayService =
      Mockito.mock(DurableGameplayReplayService.class);
  private final MovementEffectIdempotencyService movementEffectIdempotencyService =
      Mockito.mock(MovementEffectIdempotencyService.class);
  private final PlayerOutputDeliveryService playerOutputDeliveryService =
      Mockito.mock(PlayerOutputDeliveryService.class);
  private final ScriptEventPublisher scriptEventPublisher =
      Mockito.mock(ScriptEventPublisher.class);
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final TextCommandMetadataResolver builtInMetadataResolver =
      BuiltInTextCommandMetadataResolvers.builtInOnly();

  private static final Instant DISPATCH = Instant.parse("2026-04-24T00:01:00.123456Z");
  private final TickEffectRepository tickEffectRepository =
      Mockito.mock(TickEffectRepository.class);
  private DefaultDurableGameplayCommandExecutionService service;

  @BeforeEach
  void setUp() {
    when(tickEffectRepository.beginEntityDispatch(Mockito.any())).thenReturn(DISPATCH);
    service = serviceWithActions(actionStateCommandHandler);
  }

  private DefaultDurableGameplayCommandExecutionService serviceWithActions(
      ActionStateCommandHandler actions) {
    return serviceWithHandlers(actions, itemCommandHandler);
  }

  private DefaultDurableGameplayCommandExecutionService serviceWithItems(GameLogicClient client) {
    return serviceWithHandlers(
        actionStateCommandHandler,
        new ItemCommandHandler(
            new InventoryCommandHandler(client),
            new EquipmentCommandHandler(client),
            new ContainerCommandHandler(client),
            meterRegistry,
            scriptEventPublisher));
  }

  private DefaultDurableGameplayCommandExecutionService serviceWithHandlers(
      ActionStateCommandHandler actions, ItemCommandHandler items) {
    return new DefaultDurableGameplayCommandExecutionService(
        meterRegistry,
        parser,
        sessionAuthenticationService,
        moveCommandHandler,
        items,
        communicationCommandHandler,
        afkCommandHandler,
        actions,
        commandId ->
            builtInMetadataResolver
                .resolve(commandId)
                .or(() ->
                    "wave".equalsIgnoreCase(commandId) || "wave-salute".equalsIgnoreCase(commandId)
                        ? Optional.of(
                            new TextCommandMetadataResolver.ResolvedTextCommandMetadata(
                                TextCommandDispatchGroup.AUTHORED,
                                TextCommandActionCategory.SOCIAL,
                                java.util.List.of(TextCommandActionTag.COMMUNICATION)))
                        : "taunt".equalsIgnoreCase(commandId)
                            ? Optional.of(
                                new TextCommandMetadataResolver.ResolvedTextCommandMetadata(
                                    TextCommandDispatchGroup.ACTIVITY,
                                    TextCommandActionCategory.GAMEPLAY,
                                    java.util.List.of(TextCommandActionTag.COMBAT)))
                            : Optional.empty()),
        durableGameplayReplayService,
        movementEffectIdempotencyService,
        playerOutputDeliveryService,
        scriptEventPublisher,
        tickEffectRepository);
  }

  @Test
  void executeIgnoresNonDurableCommands() {
    GameplayCommand command = gameplayCommand("LOOK", "LOOK");
    when(parser.parse("LOOK"))
        .thenReturn(new TextCommand(TextCommandType.LOOK, java.util.List.of(), "LOOK"));

    Optional<DurableGameplayCommandExecutionResult> result =
        service.execute(tickEffect("tfx-1", "cmd-1"), command);

    assertThat(result).isEmpty();
    verify(moveCommandHandler, never()).prepare(Mockito.any(), Mockito.any());
  }

  @Test
  void executeIgnoresNonDurableCommandsBeforeResolvingAnAdmittedRegistry() {
    AdmittedTextCommandRegistryResolver admittedRegistryResolver =
        Mockito.mock(AdmittedTextCommandRegistryResolver.class);
    DefaultDurableGameplayCommandExecutionService admittedRegistryService =
        new DefaultDurableGameplayCommandExecutionService(
            meterRegistry,
            parser,
            admittedRegistryResolver,
            sessionAuthenticationService,
            moveCommandHandler,
            itemCommandHandler,
            communicationCommandHandler,
            afkCommandHandler,
            actionStateCommandHandler,
            builtInMetadataResolver,
            durableGameplayReplayService,
            movementEffectIdempotencyService,
            playerOutputDeliveryService,
            scriptEventPublisher,
            tickEffectRepository);
    GameplayCommand command = gameplayCommand("LOOK", "LOOK");
    when(parser.parse("LOOK"))
        .thenReturn(new TextCommand(TextCommandType.LOOK, java.util.List.of(), "LOOK"));

    Optional<DurableGameplayCommandExecutionResult> result =
        admittedRegistryService.execute(tickEffect("tfx-ignore", "cmd-ignore"), command);

    assertThat(result).isEmpty();
    verifyNoInteractions(admittedRegistryResolver, sessionAuthenticationService);
  }

  @Test
  void executeDoesNotInferActionStateFromCombatMetadata() {
    GameplayCommand command = gameplayCommand("TAUNT", "TAUNT");
    when(parser.parse("TAUNT"))
        .thenReturn(
            new TextCommand(
                "taunt", TextCommandType.AUTHORED, java.util.List.of(), "TAUNT", "taunt", null));

    Optional<DurableGameplayCommandExecutionResult> result =
        service.execute(tickEffect("tfx-combat", "cmd-combat"), command);

    assertThat(result).isEmpty();
    verify(actionStateCommandHandler, never())
        .handle(
            Mockito.any(SessionContext.class),
            Mockito.any(TextCommand.class),
            Mockito.any(),
            Mockito.any());
  }

  @Test
  void executeReturnsReplayNoOpForIdempotentMoveReplay() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    SessionContext moved =
        new SessionContext(42L, 22L, "7", "demo@example.com", 91L, "Demo", 5L, "R-2", "jwt-token");
    GameplayCommand command = gameplayCommand("MOVE", "north");
    TickEffect effect = tickEffect("tfx-1", "cmd-1");
    PlayerOutput output = PlayerOutput.message("You move north.");
    when(parser.parse("north"))
        .thenReturn(new TextCommand(TextCommandType.MOVE, java.util.List.of("north"), "north"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(moveCommandHandler.prepare(Mockito.eq(context), Mockito.any()))
        .thenReturn(new PreparedMoveCommandResult(CommandEnqueueResult.success(), output, moved));
    when(movementEffectIdempotencyService.apply("tfx-1", context, "R-2"))
        .thenReturn(new MoveEffectApplyResult(MoveEffectApplyStatus.REPLAYED, moved));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REPLAY_NOOP");
    assertThat(result.commandExecutionOutcome()).isEqualTo("APPLIED");
    assertThat(result.gameplayResult()).isEqualTo("REPLAY_NOOP");
    assertThat(
            meterRegistry
                .get("gamesession.durable.effect.execution")
                .tag("command", "MOVE")
                .tag("effect_status", "REPLAY_NOOP")
                .tag("gameplay_result", "REPLAY_NOOP")
                .counter()
                .count())
        .isEqualTo(1.0);
    verify(playerOutputDeliveryService).deliver(moved, java.util.List.of(output), true);
    verify(scriptEventPublisher).publishRegionTransitionEvents(context, moved, "tfx-1");
  }

  @Test
  void executePublishesMovementLifecycleEventsAfterFirstApply() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    SessionContext moved =
        new SessionContext(42L, 22L, "7", "demo@example.com", 91L, "Demo", 5L, "R-2", "jwt-token");
    GameplayCommand command = gameplayCommand("MOVE", "north");
    TickEffect effect = tickEffect("tfx-9", "cmd-9");
    when(parser.parse("north"))
        .thenReturn(new TextCommand(TextCommandType.MOVE, java.util.List.of("north"), "north"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(moveCommandHandler.prepare(Mockito.eq(context), Mockito.any()))
        .thenReturn(
            new PreparedMoveCommandResult(
                CommandEnqueueResult.success(), PlayerOutput.message("moved"), moved));
    when(movementEffectIdempotencyService.apply("tfx-9", context, "R-2"))
        .thenReturn(new MoveEffectApplyResult(MoveEffectApplyStatus.APPLIED, moved));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("APPLIED");
    verify(scriptEventPublisher).publishRegionTransitionEvents(context, moved, "tfx-9");
  }

  @Test
  void executeAppliesDurableItemMutationAndDeliversOutput() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("GET", "GET torch");
    TickEffect effect = tickEffect("tfx-2", "cmd-2");
    TextCommand parsed =
        new TextCommand(TextCommandType.GET, java.util.List.of("torch"), "GET torch");
    PlayerOutput output = PlayerOutput.message("You pick up Torch.");
    when(parser.parse("GET torch")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(itemCommandHandler.handle(Mockito.eq(context), Mockito.eq(parsed), Mockito.any()))
        .thenReturn(
            new TextCommandInterpretationResult(
                CommandEnqueueResult.success(), java.util.List.of(output)));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("APPLIED");
    assertThat(result.commandExecutionOutcome()).isEqualTo("APPLIED");
    assertThat(result.gameplayResult()).isEqualTo("APPLIED");
    assertThat(
            meterRegistry
                .get("gamesession.durable.effect.execution")
                .tag("command", "GET")
                .tag("effect_status", "APPLIED")
                .tag("gameplay_result", "APPLIED")
                .counter()
                .count())
        .isEqualTo(1.0);
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
    verify(scriptEventPublisher).publishCommandEvent(context, command);
  }

  @Test
  void executeRejectsDurableItemMutationAndDeliversOutput() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("PUT", "PUT ration INTO torch");
    TickEffect effect = tickEffect("tfx-3", "cmd-3");
    TextCommand parsed =
        new TextCommand(
            TextCommandType.PUT,
            java.util.List.of("ration", "INTO", "torch"),
            "PUT ration INTO torch");
    PlayerOutput output =
        PlayerOutput.error(
            "INVALID_ARGUMENT",
            "No carried item matches \"ration\"",
            "error.container.invalid-argument",
            java.util.Map.of());
    when(parser.parse("PUT ration INTO torch")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(itemCommandHandler.handle(Mockito.eq(context), Mockito.eq(parsed), Mockito.any()))
        .thenReturn(
            new TextCommandInterpretationResult(
                CommandEnqueueResult.failure(
                    "INVALID_ARGUMENT", "No carried item matches \"ration\""),
                java.util.List.of(output)));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REJECTED");
    assertThat(result.commandExecutionOutcome()).isEqualTo("COMPLETED");
    assertThat(result.gameplayResult()).isEqualTo("NOT_APPLIED");
    assertThat(result.failureCode()).isEqualTo("INVALID_ARGUMENT");
    assertThat(result.failureMessage()).isEqualTo("No carried item matches \"ration\"");
    assertThat(
            meterRegistry
                .get("gamesession.durable.effect.execution")
                .tag("command", "PUT")
                .tag("effect_status", "REJECTED")
                .tag("gameplay_result", "NOT_APPLIED")
                .counter()
                .count())
        .isEqualTo(1.0);
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
  }

  @Test
  void executeAppliesDurableCommunicationAndDeliversOutput() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("SAY", "SAY Hello there");
    TickEffect effect = tickEffect("tfx-4", "cmd-4");
    TextCommand parsed =
        new TextCommand(TextCommandType.SAY, java.util.List.of("Hello there"), "SAY Hello there");
    PlayerOutput output = PlayerOutput.message("You say, \"Hello there.\"");
    when(parser.parse("SAY Hello there")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-4")).thenReturn(Optional.empty());
    when(communicationCommandHandler.handle(context, parsed, "tfx-4"))
        .thenReturn(
            new net.firedevops.firemud.gamesession.command.text.CommunicationCommandHandlingResult(
                CommandEnqueueResult.success(), java.util.List.of(output)));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("APPLIED");
    assertThat(result.commandExecutionOutcome()).isEqualTo("APPLIED");
    assertThat(result.gameplayResult()).isEqualTo("APPLIED");
    verify(durableGameplayReplayService)
        .save(22L, 42L, "tfx-4", true, null, null, java.util.List.of(output));
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
    verify(scriptEventPublisher).publishCommandEvent(context, command);
  }

  @Test
  void executeStoresAndDeliversRejectedCommunicationAndReplaysItsErrorWithoutReexecution() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("SAY", "SAY Hello there");
    TickEffect effect = tickEffect("tfx-rejected-communication", "cmd-rejected-communication");
    TextCommand parsed =
        new TextCommand(TextCommandType.SAY, java.util.List.of("Hello there"), "SAY Hello there");
    String code = "COMMUNICATION_NOT_DELIVERED";
    String message = "Sender Account identity unavailable";
    PlayerOutput output = PlayerOutput.error(code, message);
    when(parser.parse("SAY Hello there")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-rejected-communication"))
        .thenReturn(Optional.empty())
        .thenReturn(
            Optional.of(
                new DurableGameplayReplayService.ReplayRecord(
                    false, code, message, java.util.List.of(output))));
    when(communicationCommandHandler.handle(context, parsed, "tfx-rejected-communication"))
        .thenReturn(
            new net.firedevops.firemud.gamesession.command.text.CommunicationCommandHandlingResult(
                CommandEnqueueResult.failure(code, message), java.util.List.of(output)));

    DurableGameplayCommandExecutionResult rejected = service.execute(effect, command).orElseThrow();

    assertThat(rejected.effectStatus()).isEqualTo("REJECTED");
    assertThat(rejected.commandExecutionOutcome()).isEqualTo("COMPLETED");
    assertThat(rejected.gameplayResult()).isEqualTo("NOT_APPLIED");
    assertThat(rejected.failureCode()).isEqualTo(code);
    assertThat(rejected.failureMessage()).isEqualTo(message);
    verify(durableGameplayReplayService)
        .save(
            22L,
            42L,
            "tfx-rejected-communication",
            false,
            code,
            message,
            java.util.List.of(output));
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);

    DurableGameplayCommandExecutionResult replayed = service.execute(effect, command).orElseThrow();

    assertThat(replayed.effectStatus()).isEqualTo("REPLAY_NOOP");
    assertThat(replayed.commandExecutionOutcome()).isEqualTo("COMPLETED");
    assertThat(replayed.gameplayResult()).isEqualTo("NOT_APPLIED");
    assertThat(replayed.failureCode()).isEqualTo(code);
    assertThat(replayed.failureMessage()).isEqualTo(message);
    verify(durableGameplayReplayService)
        .save(
            22L,
            42L,
            "tfx-rejected-communication",
            false,
            code,
            message,
            java.util.List.of(output));
    verify(communicationCommandHandler).handle(context, parsed, "tfx-rejected-communication");
    verify(playerOutputDeliveryService, Mockito.times(2))
        .deliver(context, java.util.List.of(output), true);
    verify(scriptEventPublisher).publishCommandEvent(context, command);
    verifyNoInteractions(
        itemCommandHandler,
        moveCommandHandler,
        afkCommandHandler,
        actionStateCommandHandler,
        movementEffectIdempotencyService);
  }

  @Test
  void executeNormalizesStaleSessionContextBeforeDurableGameplayHandling() {
    SessionContext cleared =
        new SessionContext(42L, 22L, "7", "demo@example.com", 0L, null, 0L, null, "jwt-token");
    GameplayCommand command = gameplayCommand("GET", "GET torch");
    TickEffect effect = tickEffect("tfx-stale", "cmd-stale");
    TextCommand parsed =
        new TextCommand(TextCommandType.GET, java.util.List.of("torch"), "GET torch");
    PlayerOutput output =
        PlayerOutput.error(
            "INVALID_ARGUMENT",
            "You are not in the game.",
            "error.play-required",
            java.util.Map.of());
    when(parser.parse("GET torch")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(cleared));
    when(itemCommandHandler.handle(Mockito.eq(cleared), Mockito.eq(parsed), Mockito.any()))
        .thenReturn(
            new TextCommandInterpretationResult(
                CommandEnqueueResult.failure("INVALID_ARGUMENT", "You are not in the game."),
                java.util.List.of(output)));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REJECTED");
    assertThat(result.gameplayResult()).isEqualTo("NOT_APPLIED");
    verify(itemCommandHandler).handle(Mockito.eq(cleared), Mockito.eq(parsed), Mockito.any());
    verify(playerOutputDeliveryService).deliver(cleared, java.util.List.of(output), true);
  }

  @Test
  void executeResolvesAutomationCommandByGameplayIdentityWhenSessionIdIsUnset() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("SAY", "SAY Hello there");
    command.setSessionId(0L);
    command.setTenantId(22L);
    command.setGameInstanceId(7L);
    command.setCharacterId(91L);
    command.setTargetEntityId("91");
    TickEffect effect = tickEffect("tfx-4b", "cmd-4b");
    TextCommand parsed =
        new TextCommand(TextCommandType.SAY, java.util.List.of("Hello there"), "SAY Hello there");
    PlayerOutput output = PlayerOutput.message("You say, \"Hello there.\"");
    when(parser.parse("SAY Hello there")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveByGameplayIdentity(22L, 7L, 91L))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-4b")).thenReturn(Optional.empty());
    when(communicationCommandHandler.handle(context, parsed, "tfx-4b"))
        .thenReturn(
            new net.firedevops.firemud.gamesession.command.text.CommunicationCommandHandlingResult(
                CommandEnqueueResult.success(), java.util.List.of(output)));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("APPLIED");
    verify(sessionAuthenticationService, never()).resolveUnverifiedSessionContext("0");
    verify(sessionAuthenticationService).resolveByGameplayIdentity(22L, 7L, 91L);
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
    verify(scriptEventPublisher).publishCommandEvent(context, command);
  }

  @Test
  void executeRejectsSessionlessCommandWhenTargetEntityIdIsMalformed() {
    GameplayCommand command = gameplayCommand("SAY", "SAY Hello there");
    command.setSessionId(0L);
    command.setTenantId(22L);
    command.setGameInstanceId(7L);
    command.setCharacterId(null);
    command.setTargetEntityId("npc-alpha");
    TickEffect effect = tickEffect("tfx-malformed", "cmd-malformed");
    when(parser.parse("SAY Hello there"))
        .thenReturn(
            new TextCommand(
                TextCommandType.SAY, java.util.List.of("Hello there"), "SAY Hello there"));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REJECTED");
    assertThat(result.failureCode()).isEqualTo("SESSION_NOT_FOUND");
    verify(sessionAuthenticationService, never())
        .resolveByGameplayIdentity(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyLong());
  }

  @Test
  void executeRejectsSessionlessCommandWhenTargetEntityIdIsNonPositive() {
    GameplayCommand command = gameplayCommand("SAY", "SAY Hello there");
    command.setSessionId(0L);
    command.setTenantId(22L);
    command.setGameInstanceId(7L);
    command.setCharacterId(null);
    command.setTargetEntityId("0");
    TickEffect effect = tickEffect("tfx-zero", "cmd-zero");
    when(parser.parse("SAY Hello there"))
        .thenReturn(
            new TextCommand(
                TextCommandType.SAY, java.util.List.of("Hello there"), "SAY Hello there"));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REJECTED");
    assertThat(result.failureCode()).isEqualTo("SESSION_NOT_FOUND");
    verify(sessionAuthenticationService, never())
        .resolveByGameplayIdentity(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyLong());
  }

  @Test
  void executeAppliesDurableAfkAndDeliversOutput() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("BRB", "BRB");
    TickEffect effect = tickEffect("tfx-5", "cmd-5");
    TextCommand parsed =
        new TextCommand(
            TextCommandType.AFK,
            java.util.List.of(),
            "BRB",
            "BRB",
            new net.firedevops.firemud.gamesession.command.text.TextCommandPayload.AfkRequest(
                true));
    PlayerOutput output = PlayerOutput.notice("AFK enabled.");
    when(parser.parse("BRB")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-5")).thenReturn(Optional.empty());
    when(afkCommandHandler.handle(context, parsed))
        .thenReturn(
            new net.firedevops.firemud.gamesession.command.text.AfkCommandHandlingResult(
                CommandEnqueueResult.success(), java.util.List.of(output)));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("APPLIED");
    assertThat(result.commandExecutionOutcome()).isEqualTo("APPLIED");
    assertThat(result.gameplayResult()).isEqualTo("APPLIED");
    verify(durableGameplayReplayService)
        .save(22L, 42L, "tfx-5", true, null, null, java.util.List.of(output));
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
    verify(scriptEventPublisher).publishCommandEvent(context, command);
  }

  @ParameterizedTest
  @ValueSource(strings = {"BLOCK", "wave"})
  void delayedDispatchAndFailedReplaySaveUseTheOriginalExpiryOnRetry(String name) {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    var command = actionCommand(name);
    var client = Mockito.mock(GameLogicClient.class);
    var executor = serviceWithActions(new ActionStateCommandHandler(client));
    var effect = tickEffect("action", "cmd-1");
    var databaseClock = new java.util.concurrent.atomic.AtomicReference<>(DISPATCH);
    when(tickEffectRepository.beginEntityDispatch(Mockito.any()))
        .thenAnswer(call -> databaseClock.get());
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    Instant expiry = DISPATCH.plusSeconds("BLOCK".equals(name) ? 5 : 30);
    when(client.applyActorCondition(
            Mockito.eq(context),
            Mockito.anyString(),
            Mockito.eq("ACTION_STATE"),
            Mockito.eq("action"),
            Mockito.eq(expiry),
            Mockito.anyString()))
        .thenReturn(ApplyActorConditionResponse.getDefaultInstance());
    Mockito.doThrow(new IllegalStateException("Replay write failed"))
        .doNothing()
        .when(durableGameplayReplayService)
        .save(
            Mockito.eq(22L),
            Mockito.eq(42L),
            Mockito.eq("action"),
            Mockito.eq(true),
            Mockito.isNull(),
            Mockito.isNull(),
            Mockito.anyList());

    assertThatThrownBy(() -> executor.execute(effect, command)).hasMessage("Replay write failed");
    assertThat(effect.entityDispatched()).isTrue();
    // Reload the stored row after the original condition has expired.
    databaseClock.set(DISPATCH.plusSeconds(90));
    var reloaded = tickEffect("action", "cmd-1");
    reloaded.setStatus(effect.getStatus());
    reloaded.setCompletedAt(effect.getCompletedAt());
    var result = executor.execute(reloaded, command).orElseThrow();

    assertThat(result.gameplayResult()).isEqualTo("APPLIED");
    verify(tickEffectRepository).beginEntityDispatch(Mockito.any());
    verify(client, Mockito.times(2))
        .applyActorCondition(
            Mockito.eq(context),
            Mockito.anyString(),
            Mockito.eq("ACTION_STATE"),
            Mockito.eq("action"),
            Mockito.eq(expiry),
            Mockito.anyString());
    verify(scriptEventPublisher).publishCommandEvent(context, command);
  }

  private GameplayCommand actionCommand(String name) {
    var command = gameplayCommand(name, name);
    if ("wave".equals(name)) {
      command.setAdmittedReleaseBundleId(300L);
      command.setAdmittedVersionId(41L);
      command.setDeclaredEffectsJson(authoredActionEffectsJson());
    } else {
      when(parser.parse("BLOCK"))
          .thenReturn(new TextCommand(TextCommandType.BLOCK, java.util.List.of(), "BLOCK"));
    }
    return command;
  }

  @ParameterizedTest
  @ValueSource(strings = {"BLOCK", "wave", "DROP"})
  void replacementSessionRejectsAnUndispatchedMutationWithoutAnOriginalReplay(String name) {
    GameplayCommand command;
    if ("DROP".equals(name)) {
      command = gameplayCommand("DROP", "DROP torch");
      when(parser.parse("DROP torch"))
          .thenReturn(
              new TextCommand(TextCommandType.DROP, java.util.List.of("torch"), "DROP torch"));
    } else {
      command = actionCommand(name);
    }
    resumeOnReplacementSession();

    var result = service.execute(tickEffect("unsent", "cmd-1"), command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REJECTED");
    assertThat(result.commandExecutionOutcome()).isEqualTo("COMPLETED");
    assertThat(result.gameplayResult()).isEqualTo("NOT_APPLIED");
    assertThat(result.failureCode()).isEqualTo("STALE_SESSION_CONTEXT");
    if ("DROP".equals(name)) {
      verifyNoInteractions(durableGameplayReplayService);
    } else {
      verify(durableGameplayReplayService, Mockito.only()).find(22L, 42L, "unsent");
    }
    verifyNoInteractions(
        actionStateCommandHandler,
        itemCommandHandler,
        tickEffectRepository,
        scriptEventPublisher,
        playerOutputDeliveryService);
  }

  @ParameterizedTest
  @ValueSource(strings = {"BLOCK", "wave"})
  void resumedActionWithoutAnOriginalReplayRemainsPending(String name) {
    var command = actionCommand(name);
    var effect = dispatchedEffect("uncertain");
    resumeOnReplacementSession();
    var result = service.execute(effect, command).orElseThrow();

    assertThat(result.gameplayResult()).isEqualTo("PENDING");
    verify(durableGameplayReplayService).find(22L, 42L, "uncertain");
    verifyNoInteractions(
        actionStateCommandHandler,
        tickEffectRepository,
        scriptEventPublisher,
        playerOutputDeliveryService);
  }

  @Test
  void invalidBlockCanFinishAfterItsReplayWriteFailsWithoutDispatching() {
    var context = GameplayCommandTestFixtures.durableDemo();
    var command = gameplayCommand("BLOCK", "BLOCK now");
    var effect = tickEffect("invalid", "cmd-1");
    var client = Mockito.mock(GameLogicClient.class);
    var executor = serviceWithActions(new ActionStateCommandHandler(client));
    when(parser.parse("BLOCK now"))
        .thenReturn(new TextCommand(TextCommandType.BLOCK, java.util.List.of("now"), "BLOCK now"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    var outputs = java.util.List.of(PlayerOutput.notice("Usage: BLOCK"));
    Mockito.doThrow(new IllegalStateException("Replay write failed"))
        .doNothing()
        .when(durableGameplayReplayService)
        .save(22L, 42L, "invalid", false, "INVALID_ARGUMENT", "Usage: BLOCK", outputs);

    assertThatThrownBy(() -> executor.execute(effect, command)).hasMessage("Replay write failed");
    assertThat(effect.getStatus()).isEqualTo("DRAINED");
    var result = executor.execute(effect, command).orElseThrow();
    assertThat(result.effectStatus()).isEqualTo("REJECTED");
    assertThat(result.failureCode()).isEqualTo("INVALID_ARGUMENT");
    verify(durableGameplayReplayService, Mockito.times(2))
        .save(22L, 42L, "invalid", false, "INVALID_ARGUMENT", "Usage: BLOCK", outputs);
    verify(playerOutputDeliveryService).deliver(context, outputs, true);
    verifyNoInteractions(tickEffectRepository, client);
  }

  @Test
  void lostConditionReplyCannotCacheARejectionOrSuppressRetry() {
    var context = GameplayCommandTestFixtures.durableDemo();
    var command = actionCommand("BLOCK");
    var effect = tickEffect("block", "cmd-1");
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    var client = Mockito.mock(GameLogicClient.class);
    var executor = serviceWithActions(new ActionStateCommandHandler(client));
    when(client.applyActorCondition(
            Mockito.eq(context),
            Mockito.eq("blocking"),
            Mockito.eq("ACTION_STATE"),
            Mockito.eq("block"),
            Mockito.eq(DISPATCH.plusSeconds(5)),
            Mockito.anyString()))
        .thenReturn(
            ApplyActorConditionResponse.newBuilder()
                .setError(ErrorDetail.newBuilder().setCode("ACTOR_STATE_UNAVAILABLE"))
                .build())
        .thenReturn(ApplyActorConditionResponse.getDefaultInstance());

    assertThat(executor.execute(effect, command).orElseThrow().gameplayResult())
        .isEqualTo("PENDING");
    verify(durableGameplayReplayService, Mockito.only()).find(22L, 42L, "block");
    assertThat(executor.execute(effect, command).orElseThrow().gameplayResult())
        .isEqualTo("APPLIED");
    verify(tickEffectRepository).beginEntityDispatch(Mockito.any());
    verify(durableGameplayReplayService)
        .save(
            22L,
            42L,
            "block",
            true,
            null,
            null,
            java.util.List.of(PlayerOutput.notice("You brace for the next blow.")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"GET", "DROP", "WEAR", "REMOVE", "PUT", "TAKE"})
  void invalidItemCanBeRejectedAgainAfterLostFinalization(String name) {
    var context = GameplayCommandTestFixtures.durableDemo();
    var command = gameplayCommand(name, name);
    var effect = tickEffect("invalid", "cmd-1");
    var client = Mockito.mock(GameLogicClient.class);
    var executor = serviceWithItems(client);
    when(parser.parse(name))
        .thenReturn(new TextCommand(TextCommandType.valueOf(name), java.util.List.of(), name));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));

    // Lose the terminal write and execute the same unfinished effect again.
    for (int attempt = 0; attempt < 2; attempt++) {
      var result = executor.execute(effect, command).orElseThrow();
      assertThat(result.effectStatus()).isEqualTo("REJECTED");
      assertThat(result.failureCode()).isEqualTo("INVALID_ARGUMENT");
      assertThat(effect.getStatus()).isEqualTo("DRAINED");
    }
    verifyNoInteractions(client, tickEffectRepository);
  }

  @ParameterizedTest
  @ValueSource(strings = {"BLOCK", "DROP"})
  void sessionlessMutationCannotBorrowTheLivePlayersSession(String name) {
    var context = GameplayCommandTestFixtures.durableDemo();
    var command = gameplayCommand(name, "BLOCK".equals(name) ? "BLOCK" : "DROP torch");
    command.setSessionId(0L);
    command.setAccountUuid(null);
    var args = "BLOCK".equals(name) ? java.util.List.<String>of() : java.util.List.of("torch");
    when(parser.parse(command.getCommandText()))
        .thenReturn(new TextCommand(TextCommandType.valueOf(name), args, command.getCommandText()));
    when(sessionAuthenticationService.resolveByGameplayIdentity(
            context.tenantId(), context.gameInstanceId(), context.characterId()))
        .thenReturn(Optional.of(context));

    var fresh = service.execute(tickEffect("unsent", "cmd-1"), command).orElseThrow();
    assertThat(fresh.effectStatus()).isEqualTo("REJECTED");
    assertThat(fresh.failureCode()).isEqualTo("STALE_SESSION_CONTEXT");
    var retry = service.execute(dispatchedEffect("uncertain"), command).orElseThrow();
    assertThat(retry.gameplayResult()).isEqualTo("PENDING");
    verifyNoInteractions(
        actionStateCommandHandler,
        itemCommandHandler,
        tickEffectRepository,
        durableGameplayReplayService,
        scriptEventPublisher,
        playerOutputDeliveryService);
  }

  @Test
  void rereadingInventoryCannotSettleAnUncertainMutation() {
    var context = GameplayCommandTestFixtures.durableDemo();
    var command = gameplayCommand("INVENTORY", "INVENTORY");
    when(parser.parse("INVENTORY"))
        .thenReturn(new TextCommand(TextCommandType.INVENTORY, java.util.List.of(), "INVENTORY"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));

    var result = service.execute(dispatchedEffect("drop"), command).orElseThrow();

    assertThat(result.gameplayResult()).isEqualTo("PENDING");
    verifyNoInteractions(itemCommandHandler, tickEffectRepository, playerOutputDeliveryService);
  }

  @Test
  void missingItemAfterLostDropReplyCannotDisproveAnEarlierCommit() {
    var context = GameplayCommandTestFixtures.durableDemo();
    var command = gameplayCommand("DROP", "DROP torch");
    var effect = tickEffect("drop", "cmd-1");
    var client = Mockito.mock(GameLogicClient.class);
    var executor = serviceWithItems(client);
    when(parser.parse("DROP torch"))
        .thenReturn(
            new TextCommand(TextCommandType.DROP, java.util.List.of("torch"), "DROP torch"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(client.dropCarriedItem(context, "torch", 1, "drop"))
        .thenReturn(
            DropItemToRoomResponse.newBuilder()
                .setError(ErrorDetail.newBuilder().setCode("INVENTORY_UNAVAILABLE"))
                .build(),
            DropItemToRoomResponse.newBuilder()
                .setError(
                    ErrorDetail.newBuilder()
                        .setCode("INVALID_ARGUMENT")
                        .setMessage("No carried item matches torch"))
                .build());
    for (int attempt = 0; attempt < 2; attempt++) {
      var result = executor.execute(effect, command).orElseThrow();
      assertThat(result.gameplayResult()).isEqualTo("PENDING");
      assertThat(effect.entityDispatched()).isTrue();
    }
    verify(client, Mockito.times(2)).dropCarriedItem(context, "torch", 1, "drop");
    verify(tickEffectRepository, Mockito.only()).beginEntityDispatch(effect);
    verifyNoInteractions(playerOutputDeliveryService);
  }

  @Test
  void resumedDropCannotReplaceTheOriginalSessionAfterLostFinalization() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    var command = gameplayCommand("DROP", "DROP torch");
    var parsed = new TextCommand(TextCommandType.DROP, java.util.List.of("torch"), "DROP torch");
    when(parser.parse("DROP torch")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    var client = Mockito.mock(GameLogicClient.class);
    var executor = serviceWithItems(client);
    when(client.dropCarriedItem(context, "torch", 1, "drop"))
        .thenReturn(DropItemToRoomResponse.getDefaultInstance());
    when(client.queryInventory(context)).thenReturn(QueryInventoryResponse.getDefaultInstance());
    when(client.listRoomGroundInventory(context, context.roomInstanceId()))
        .thenReturn(ListRoomGroundInventoryResponse.getDefaultInstance());
    var first = tickEffect("drop", "cmd-1");
    assertThat(executor.execute(first, command).orElseThrow().gameplayResult())
        .isEqualTo("APPLIED");

    resumeOnReplacementSession();
    var uncertain = dispatchedEffect("drop");
    var resumed = executor.execute(uncertain, command).orElseThrow();
    assertThat(resumed.gameplayResult()).isEqualTo("PENDING");
    assertThat(resumed.effectStatus()).isEqualTo(TickEffect.ENTITY_DISPATCHED);
    var order = Mockito.inOrder(tickEffectRepository, client);
    order.verify(tickEffectRepository).beginEntityDispatch(first);
    order.verify(client).dropCarriedItem(context, "torch", 1, "drop");
    order.verify(client).queryInventory(context);
    order.verify(client).listRoomGroundInventory(context, context.roomInstanceId());
    order.verifyNoMoreInteractions();
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    assertThat(executor.execute(uncertain, command).orElseThrow().gameplayResult())
        .isEqualTo("APPLIED");
    verify(client, Mockito.times(2)).dropCarriedItem(context, "torch", 1, "drop");
    verify(tickEffectRepository).beginEntityDispatch(Mockito.any());
    verify(scriptEventPublisher).publishCommandEvent(context, command);
  }

  private TickEffect dispatchedEffect(String effectId) {
    TickEffect effect = tickEffect(effectId, "cmd-1");
    effect.setStatus(TickEffect.ENTITY_DISPATCHED);
    effect.setCompletedAt(DISPATCH);
    return effect;
  }

  private SessionContext resumeOnReplacementSession() {
    var replacement =
        new SessionContext(
            43L,
            22L,
            GameplayCommandTestFixtures.durableDemo().accountId(),
            "demo@example.com",
            91L,
            "Demo",
            5L,
            "R-1",
            "jwt-token");
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.empty());
    when(sessionAuthenticationService.resolveByGameplayIdentity(22L, 5L, 91L))
        .thenReturn(Optional.of(replacement));
    return replacement;
  }

  @Test
  void executeAppliesDurableBlockAndStoresReplay() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("GUARD", "GUARD");
    TickEffect effect = tickEffect("tfx-6", "cmd-6");
    TextCommand parsed =
        new TextCommand(TextCommandType.BLOCK, java.util.List.of(), "GUARD", "GUARD", null);
    PlayerOutput output = PlayerOutput.notice("You brace for the next blow.");
    when(parser.parse("GUARD")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-6")).thenReturn(Optional.empty());
    var client = Mockito.mock(GameLogicClient.class);
    when(client.applyActorCondition(
            Mockito.eq(context),
            Mockito.eq("blocking"),
            Mockito.eq("ACTION_STATE"),
            Mockito.eq("tfx-6"),
            Mockito.eq(DISPATCH.plusSeconds(5)),
            Mockito.anyString()))
        .thenReturn(ApplyActorConditionResponse.getDefaultInstance());
    var executor = serviceWithActions(new ActionStateCommandHandler(client));

    DurableGameplayCommandExecutionResult result = executor.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("APPLIED");
    assertThat(result.commandExecutionOutcome()).isEqualTo("APPLIED");
    assertThat(result.gameplayResult()).isEqualTo("APPLIED");
    verify(durableGameplayReplayService)
        .save(22L, 42L, "tfx-6", true, null, null, java.util.List.of(output));
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
    verify(scriptEventPublisher).publishCommandEvent(context, command);
  }

  @Test
  void executeReplaysStoredCommunicationWithoutInvokingHandler() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("SAY", "SAY Hello there");
    TickEffect effect = tickEffect("tfx-6", "cmd-6");
    TextCommand parsed =
        new TextCommand(TextCommandType.SAY, java.util.List.of("Hello there"), "SAY Hello there");
    PlayerOutput output = PlayerOutput.message("You say, \"Hello there.\"");
    when(parser.parse("SAY Hello there")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-6"))
        .thenReturn(
            Optional.of(
                new DurableGameplayReplayService.ReplayRecord(
                    true, null, null, java.util.List.of(output))));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REPLAY_NOOP");
    assertThat(result.commandExecutionOutcome()).isEqualTo("APPLIED");
    assertThat(result.gameplayResult()).isEqualTo("REPLAY_NOOP");
    verify(communicationCommandHandler, never()).handle(Mockito.any(), Mockito.any());
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
    verify(scriptEventPublisher, never()).publishCommandEvent(context, command);
  }

  @Test
  void executeReplaysStoredRejectedAfkWithoutInvokingHandler() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("AFK", "AFK");
    TickEffect effect = tickEffect("tfx-7", "cmd-7");
    TextCommand parsed =
        new TextCommand(
            TextCommandType.AFK,
            java.util.List.of(),
            "AFK",
            "AFK",
            new net.firedevops.firemud.gamesession.command.text.TextCommandPayload.AfkRequest(
                true));
    PlayerOutput output = PlayerOutput.error("INVALID_ARGUMENT", "AFK command rejected");
    when(parser.parse("AFK")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-7"))
        .thenReturn(
            Optional.of(
                new DurableGameplayReplayService.ReplayRecord(
                    false, "INVALID_ARGUMENT", "AFK command rejected", java.util.List.of(output))));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REPLAY_NOOP");
    assertThat(result.commandExecutionOutcome()).isEqualTo("COMPLETED");
    assertThat(result.gameplayResult()).isEqualTo("NOT_APPLIED");
    assertThat(result.failureCode()).isEqualTo("INVALID_ARGUMENT");
    verify(afkCommandHandler, never())
        .handle(Mockito.any(SessionContext.class), Mockito.any(TextCommand.class));
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
  }

  @Test
  void executeReplaysStoredBlockWithoutInvokingHandler() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("BLOCK", "BLOCK");
    TickEffect effect = tickEffect("tfx-7b", "cmd-7b");
    TextCommand parsed = new TextCommand(TextCommandType.BLOCK, java.util.List.of(), "BLOCK");
    PlayerOutput output = PlayerOutput.notice("You brace for the next blow.");
    when(parser.parse("BLOCK")).thenReturn(parsed);
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-7b"))
        .thenReturn(
            Optional.of(
                new DurableGameplayReplayService.ReplayRecord(
                    true, null, null, java.util.List.of(output))));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REPLAY_NOOP");
    assertThat(result.commandExecutionOutcome()).isEqualTo("APPLIED");
    assertThat(result.gameplayResult()).isEqualTo("REPLAY_NOOP");
    verify(actionStateCommandHandler, never())
        .handle(
            Mockito.any(SessionContext.class),
            Mockito.any(TextCommand.class),
            Mockito.any(),
            Mockito.any());
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
    verify(scriptEventPublisher, never()).publishCommandEvent(context, command);
  }

  @Test
  void executeAppliesPersistedAuthoredActionSnapshotWithoutLiveMetadata() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("wave", "wave captain");
    command.setAdmittedReleaseBundleId(300L);
    command.setAdmittedVersionId(41L);
    command.setDeclaredEffectsJson(authoredActionEffectsJson());
    TickEffect effect = tickEffect("tfx-8", "cmd-8");
    PlayerOutput output = PlayerOutput.notice("Action applied.");
    when(parser.parse("wave captain"))
        .thenReturn(new TextCommand(TextCommandType.UNKNOWN, java.util.List.of(), "wave captain"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-8")).thenReturn(Optional.empty());
    when(actionStateCommandHandler.apply(
            context,
            "SALUTING",
            java.time.Duration.ofSeconds(30),
            "{\"modifiers\":[{\"operation\":\"ADD\",\"target_key\":\"block_mitigation\",\"value\":1}]}",
            "tfx-8",
            DISPATCH,
            "Action applied."))
        .thenReturn(
            new ActionStateCommandHandlingResult(
                CommandEnqueueResult.success(), java.util.List.of(output)));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("APPLIED");
    verify(actionStateCommandHandler)
        .apply(
            context,
            "SALUTING",
            java.time.Duration.ofSeconds(30),
            "{\"modifiers\":[{\"operation\":\"ADD\",\"target_key\":\"block_mitigation\",\"value\":1}]}",
            "tfx-8",
            DISPATCH,
            "Action applied.");
    verify(durableGameplayReplayService)
        .save(22L, 42L, "tfx-8", true, null, null, java.util.List.of(output));
    verify(scriptEventPublisher).publishCommandEvent(context, command);
  }

  @Test
  void executeReplaysPersistedAuthoredActionWithoutApplyingItsSnapshotAgain() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("wave", "wave captain");
    command.setAdmittedReleaseBundleId(300L);
    command.setAdmittedVersionId(41L);
    command.setDeclaredEffectsJson(authoredActionEffectsJson());
    TickEffect effect = tickEffect("tfx-8b", "cmd-8b");
    PlayerOutput output = PlayerOutput.notice("Action applied.");
    when(parser.parse("wave captain"))
        .thenReturn(new TextCommand(TextCommandType.UNKNOWN, java.util.List.of(), "wave captain"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));
    when(durableGameplayReplayService.find(22L, 42L, "tfx-8b"))
        .thenReturn(
            Optional.of(
                new DurableGameplayReplayService.ReplayRecord(
                    true, null, null, java.util.List.of(output))));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REPLAY_NOOP");
    verify(actionStateCommandHandler, never())
        .apply(
            Mockito.any(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString());
    verify(playerOutputDeliveryService).deliver(context, java.util.List.of(output), true);
    verify(scriptEventPublisher, never()).publishCommandEvent(context, command);
  }

  @Test
  void executeReplaysAuthoredSnapshotAgainstItsOriginalSessionAfterSessionResumption() {
    AdmittedTextCommandRegistryResolver admittedRegistryResolver =
        Mockito.mock(AdmittedTextCommandRegistryResolver.class);
    DefaultDurableGameplayCommandExecutionService admittedRegistryService =
        new DefaultDurableGameplayCommandExecutionService(
            meterRegistry,
            parser,
            admittedRegistryResolver,
            sessionAuthenticationService,
            moveCommandHandler,
            itemCommandHandler,
            communicationCommandHandler,
            afkCommandHandler,
            actionStateCommandHandler,
            builtInMetadataResolver,
            durableGameplayReplayService,
            movementEffectIdempotencyService,
            playerOutputDeliveryService,
            scriptEventPublisher,
            tickEffectRepository);
    SessionContext resumedContext = resumeOnReplacementSession();
    GameplayCommand command = gameplayCommand("wave", "wave captain");
    command.setAdmittedReleaseBundleId(300L);
    command.setAdmittedVersionId(41L);
    command.setDeclaredEffectsJson(authoredActionEffectsJson());
    TickEffect effect = dispatchedEffect("tfx-resumed-authored");
    PlayerOutput output = PlayerOutput.notice("Action applied.");
    when(durableGameplayReplayService.find(22L, 42L, "tfx-resumed-authored"))
        .thenReturn(
            Optional.of(
                new DurableGameplayReplayService.ReplayRecord(
                    true, null, null, java.util.List.of(output))));

    DurableGameplayCommandExecutionResult result =
        admittedRegistryService.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REPLAY_NOOP");
    verify(sessionAuthenticationService).resolveUnverifiedSessionContext("42");
    verify(sessionAuthenticationService).resolveByGameplayIdentity(22L, 5L, 91L);
    verify(durableGameplayReplayService).find(22L, 42L, "tfx-resumed-authored");
    verify(playerOutputDeliveryService).deliver(resumedContext, java.util.List.of(output), true);
    verifyNoInteractions(admittedRegistryResolver, parser);
    verify(actionStateCommandHandler, never())
        .apply(
            Mockito.any(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString());
    verify(scriptEventPublisher, never()).publishCommandEvent(resumedContext, command);
  }

  @Test
  void executeRejectsAuthoredActionWhenTheSessionSwitchedGameplayIdentity() {
    SessionContext switchedContext =
        new SessionContext(42L, 22L, "7", "demo@example.com", 92L, "Other", 5L, "R-1", "jwt-token");
    GameplayCommand command = gameplayCommand("wave", "wave captain");
    command.setAdmittedReleaseBundleId(300L);
    command.setAdmittedVersionId(41L);
    command.setDeclaredEffectsJson(authoredActionEffectsJson());
    TickEffect effect = tickEffect("tfx-stale-identity", "cmd-stale-identity");
    when(parser.parse("wave captain"))
        .thenReturn(new TextCommand(TextCommandType.UNKNOWN, java.util.List.of(), "wave captain"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(switchedContext));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.effectStatus()).isEqualTo("REJECTED");
    assertThat(result.failureCode()).isEqualTo("STALE_SESSION_CONTEXT");
    verifyNoInteractions(
        durableGameplayReplayService, actionStateCommandHandler, scriptEventPublisher);
  }

  @Test
  void executeRejectsMalformedAuthoredSnapshotBeforeReplayOrScriptPublication() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("wave", "wave captain");
    command.setAdmittedReleaseBundleId(300L);
    command.setAdmittedVersionId(41L);
    command.setDeclaredEffectsJson("[{\"effectKind\":\"UNSUPPORTED\"}]");
    TickEffect effect = tickEffect("tfx-8", "cmd-8");
    when(parser.parse("wave captain"))
        .thenReturn(new TextCommand(TextCommandType.UNKNOWN, java.util.List.of(), "wave captain"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.failureCode()).isEqualTo("AUTHORED_ACTION_SNAPSHOT_INVALID");
    verify(durableGameplayReplayService, never())
        .find(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyString());
    verify(playerOutputDeliveryService, never())
        .deliver(Mockito.any(), Mockito.anyList(), Mockito.anyBoolean());
    verify(scriptEventPublisher, never()).publishCommandEvent(context, command);
  }

  @Test
  void executeRejectsAuthoredSnapshotWithAnInvalidModifierBeforeReplay() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("wave", "wave captain");
    command.setAdmittedReleaseBundleId(300L);
    command.setAdmittedVersionId(41L);
    command.setDeclaredEffectsJson(
        """
        [{
          "effectKind": "APPLY_ACTION_STATE",
          "schemaVersion": 1,
          "targeting": "SELF",
          "replayPolicy": "EFFECT_IDEMPOTENT",
          "payload": {
            "conditionKey": "SALUTING",
            "durationSeconds": 30,
            "effectPayload": {"modifiers": [{"operation": "ARBITRARY", "target_key": "flag", "value": 1}]}
          }
        }]
        """);
    TickEffect effect = tickEffect("tfx-invalid-modifier", "cmd-invalid-modifier");
    when(parser.parse("wave captain"))
        .thenReturn(new TextCommand(TextCommandType.UNKNOWN, java.util.List.of(), "wave captain"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));

    DurableGameplayCommandExecutionResult result = service.execute(effect, command).orElseThrow();

    assertThat(result.failureCode()).isEqualTo("AUTHORED_ACTION_SNAPSHOT_INVALID");
    verify(durableGameplayReplayService, never())
        .find(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyString());
    verify(actionStateCommandHandler, never())
        .apply(
            Mockito.any(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString());
  }

  @Test
  void executeRejectsAuthoredSnapshotAboveTheSharedDurationLimitBeforeReplay() {
    SessionContext context = GameplayCommandTestFixtures.durableDemo();
    GameplayCommand command = gameplayCommand("wave", "wave captain");
    command.setAdmittedReleaseBundleId(300L);
    command.setAdmittedVersionId(41L);
    command.setDeclaredEffectsJson(
        authoredActionEffectsJson()
            .replace("\"durationSeconds\": 30", "\"durationSeconds\": 3601"));
    when(parser.parse("wave captain"))
        .thenReturn(new TextCommand(TextCommandType.UNKNOWN, java.util.List.of(), "wave captain"));
    when(sessionAuthenticationService.resolveUnverifiedSessionContext("42"))
        .thenReturn(Optional.of(context));

    DurableGameplayCommandExecutionResult result =
        service
            .execute(tickEffect("tfx-invalid-duration", "cmd-invalid-duration"), command)
            .orElseThrow();

    assertThat(result.failureCode()).isEqualTo("AUTHORED_ACTION_SNAPSHOT_INVALID");
    verify(durableGameplayReplayService, never())
        .find(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyString());
    verify(actionStateCommandHandler, never())
        .apply(
            Mockito.any(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString(),
            Mockito.anyString(),
            Mockito.any(),
            Mockito.anyString());
  }

  private String authoredActionEffectsJson() {
    return """
    [{
      "effectKind": "APPLY_ACTION_STATE",
      "schemaVersion": 1,
      "targeting": "SELF",
      "replayPolicy": "EFFECT_IDEMPOTENT",
      "payload": {
        "conditionKey": "SALUTING",
        "durationSeconds": 30,
        "effectPayload": {
          "modifiers": [
            {"operation": "ADD", "target_key": "block_mitigation", "value": 1}
          ]
        }
      }
    }]
    """;
  }

  private GameplayCommand gameplayCommand(String commandName, String commandText) {
    return GameplayCommandTestFixtures.durableDemoCommand(commandName, commandText);
  }

  private TickEffect tickEffect(String effectId, String commandId) {
    TickEffect effect = new TickEffect();
    effect.setEffectId(effectId);
    effect.setCommandId(commandId);
    effect.setStatus("DRAINED");
    effect.setCompletedAt(DISPATCH.minusSeconds(60));
    return effect;
  }
}
