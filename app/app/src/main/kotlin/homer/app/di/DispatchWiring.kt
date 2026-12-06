package homer.app.di

import homer.app.config.DispatchTuning
import homer.app.models.AppConfig
import homer.app.services.DerivedRunStarter
import homer.app.services.DispatchGroupService
import homer.app.services.DispatchRecordService
import homer.app.services.DispatchService
import homer.app.services.DispatchTargetGate
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope

/** The [DispatchTargetGate] the single and the grouped registration path share (ADR-0021, ADR-0109). */
internal fun Scope.buildDispatchTargetGate(): DispatchTargetGate =
    DispatchTargetGate(
        authorizer = get(),
        agentsService = get(),
        agentInputResolver = get(),
        processManager = get(),
        logger = get { parametersOf("homer.app.services.DispatchTargetGate") },
    )

/** The [DerivedRunStarter] every server-derived start path (dispatch, continuation, hook) shares. ADR-0092. */
internal fun Scope.buildDerivedRunStarter(): DerivedRunStarter =
    DerivedRunStarter(
        agentsService = get(),
        authorizer = get(),
        agentRunStarter = get(),
        agentInputResolver = get(),
        processManager = get(),
        logger = get { parametersOf("homer.app.services.DerivedRunStarter") },
    )

/** The [DispatchRecordService] (ADR-0021), the registration and row-administration half of ask-and-dispatch. */
internal fun Scope.buildDispatchRecordService(): DispatchRecordService =
    DispatchRecordService(
        repository = get(),
        questionsService = get(),
        targetGate = get(),
        broadcaster = get(),
        logger = get { parametersOf("homer.app.services.DispatchRecordService") },
        tuning = get<DispatchTuning>(),
    )

/** The [DispatchGroupService] (ADR-0109), wired from the dispatch and question config sections. */
internal fun Scope.buildDispatchGroupService(): DispatchGroupService =
    DispatchGroupService(
        repository = get(),
        questionsService = get(),
        targetGate = get(),
        broadcaster = get(),
        logger = get { parametersOf("homer.app.services.DispatchGroupService") },
        tuning = get<DispatchTuning>(),
    )

/** The [DispatchService] (ADR-0021), with the [DispatchGroupService] it fires GROUP dispatches through. */
internal fun Scope.buildDispatchService(): DispatchService =
    DispatchService(
        repository = get(),
        questionsService = get(),
        groupService = get(),
        derivedRunStarter = get(),
        logger = get { parametersOf("homer.app.services.DispatchService") },
        tuning = get<DispatchTuning>(),
    )
