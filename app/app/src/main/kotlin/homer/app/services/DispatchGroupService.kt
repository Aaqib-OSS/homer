package homer.app.services

import homer.app.config.DispatchTuning
import homer.app.exceptions.DispatchGroupAnswersTooLargeException
import homer.app.exceptions.DispatchGroupTooLargeException
import homer.app.exceptions.TooManyOpenQuestionsException
import homer.app.exceptions.TooManyPendingDispatchesException
import homer.app.exceptions.ValidationException
import homer.app.infra.validatePayloadParam
import homer.app.services.QuestionsService.Question
import homer.app.services.persistence.DispatchRepository
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import java.util.UUID

/**
 * Grouped ask-and-dispatch: N questions answered independently, the target started once after the
 * last with every answer in question order. [create] runs the gates of [DispatchRecordService.create],
 * and [DispatchService.fire] consults [aggregateAnswers] before it claims the group. See ADR-0109.
 */
internal class DispatchGroupService(
    private val repository: DispatchRepository,
    private val questionsService: QuestionsService,
    private val targetGate: DispatchTargetGate,
    private val broadcaster: ProcessEventBroadcaster,
    private val logger: Logger,
    private val tuning: DispatchTuning = DispatchTuning(),
) {
    /** The bound [create] enforces; the MCP tool and `homer-ask.sh` name it in their help. */
    val maxGroupSize: Int get() = tuning.dispatch.maxGroupSize

    /** One question of the group being registered: its text and its optional answer options. */
    data class QuestionSpec(
        val text: String,
        val options: List<String> = emptyList(),
    )

    data class CreateResult(
        val dispatchId: Int,
        val questionIds: List<String>,
    )

    /**
     * Registers [questions] as one GROUP dispatch to [agent]. The size bounds are checked before any
     * other gate and any row, so a refused group leaves nothing behind. The group counts against the
     * global PENDING cap and the origin process's open-question cap. See ADR-0109.
     */
    suspend fun create(
        originProcessId: Int,
        questions: List<QuestionSpec>,
        agent: String,
        answerParam: String,
        params: Map<String, String>,
        ttlSec: Int?,
    ): CreateResult {
        if (questions.isEmpty()) {
            throw ValidationException("A dispatch group needs at least one question", "questions")
        }
        if (questions.size > tuning.dispatch.maxGroupSize) {
            throw DispatchGroupTooLargeException(tuning.dispatch.maxGroupSize)
        }
        val registration = questionsService.liveRegistration(originProcessId)
        validatePayloadParam(answerParam, "answerParam", params)
        questions.forEach { questionsService.validateQuestionInput(it.text, it.options) }
        val effectiveTtl = ttlSec ?: tuning.dispatch.defaultTtlSec
        val owner = targetGate.check(originProcessId, registration.agentName, agent, answerParam, params, effectiveTtl, "Dispatch group")
        val now = tuning.nowSec()
        val members = questions.map { targetGate.questionRow(originProcessId, registration.agentName, it.text, it.options, now) }
        val dispatch =
            targetGate.dispatchRow(
                // A sentinel, not a question id: `dispatches.question_id` is uniquely indexed and a
                // GROUP row names no single question. See ADR-0109.
                questionId = GROUP_QUESTION_ID_PREFIX + UUID.randomUUID(),
                agent = agent,
                answerParam = answerParam,
                params = params,
                originProcessId = originProcessId,
                originAgentName = registration.agentName,
                effectiveTtl = effectiveTtl,
                now = now,
                owner = owner,
                kind = DispatchKind.GROUP,
            )
        val dispatchId = insertGroup(members, dispatch)
        // Ids and counts only: the questions' text is workspace-controlled. ADR-0047 rule 7.
        logger.info(
            "Process {} registered dispatch group {} of {} question(s) -> agent '{}'",
            originProcessId,
            dispatchId,
            members.size,
            agent,
        )
        members.forEach { broadcaster.emit(ProcessEvent.QuestionAsked(originProcessId, it.id, registration.agentName)) }
        return CreateResult(dispatchId, members.map { it.id })
    }

    private suspend fun insertGroup(
        members: List<Question>,
        dispatch: Dispatch,
    ): Int =
        when (
            val outcome =
                repository.createGroup(members, dispatch, tuning.dispatch.maxPending, tuning.questions.maxOpenPerProcess)
        ) {
            is DispatchRepository.GroupCreateOutcome.Created -> {
                outcome.dispatchId
            }

            DispatchRepository.GroupCreateOutcome.PendingCapReached -> {
                throw TooManyPendingDispatchesException(tuning.dispatch.maxPending)
            }

            DispatchRepository.GroupCreateOutcome.OpenQuestionCapReached -> {
                throw TooManyOpenQuestionsException(dispatch.originProcessId, tuning.questions.maxOpenPerProcess)
            }
        }

    /**
     * The member answers as a JSON array in question order, or null while any member is OPEN or none exist.
     * Throws [DispatchGroupAnswersTooLargeException] over [MAX_ANSWER_BYTES]; the caller settles it FAILED. See ADR-0109.
     */
    suspend fun aggregateAnswers(dispatchId: Int): String? {
        val members = repository.groupMembers(dispatchId)
        if (members.isEmpty()) return null
        val answers = members.map { it.answer ?: return null }
        val payload = Json.encodeToString(stringListSerializer, answers)
        if (payload.toByteArray(Charsets.UTF_8).size > MAX_ANSWER_BYTES) {
            throw DispatchGroupAnswersTooLargeException(MAX_ANSWER_BYTES)
        }
        return payload
    }

    companion object {
        /**
         * The prefix of a GROUP dispatch row's synthetic `question_id`. It can never collide
         * with a real question id, which is a bare UUID.
         */
        const val GROUP_QUESTION_ID_PREFIX = "group:"

        /**
         * Cap on the aggregated answers in UTF-8 bytes. Each answer is at most `questions.maxTextLength` characters,
         * but multi-byte text, JSON escapes or a raised `dispatch.maxGroupSize` can still reach it. See ADR-0109.
         */
        const val MAX_ANSWER_BYTES = 256 * 1024

        private val stringListSerializer = ListSerializer(String.serializer())
    }
}
