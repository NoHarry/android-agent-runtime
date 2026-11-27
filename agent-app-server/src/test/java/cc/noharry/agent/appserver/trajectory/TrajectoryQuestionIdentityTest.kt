@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
package cc.noharry.agent.appserver.trajectory

import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventType
import org.junit.Assert.*
import org.junit.Test

class TrajectoryQuestionIdentityTest {
    @Test fun importedAndNewQuestionsCloseUsingTheirRecordIdentity() {
        for (legacyItem in listOf(null, "legacy-question-uuid/0")) {
            val asked = SessionEvent(threadId = "th", seq = 7, recordedAtEpochMillis = 1,
                type = SessionEventType.QUESTION_ASKED, turnId = "t", spanId = "t",
                payload = SessionEventPayload.QuestionAsked(null, "Which?", listOf("one"), true, item = legacyItem))
            val closed = asked.copy(seq = 9, type = SessionEventType.QUESTION_CLOSED,
                payload = SessionEventPayload.QuestionClosed(7, "ANSWER", answer = 8))
            val before = asked.toTrajectoryRecord()
            val after = closed.toTrajectoryRecord()
            assertEquals("7", before.rich!!.question!!.questionId)
            assertEquals(before.rich!!.question!!.questionId, after.rich!!.question!!.questionId)
            assertEquals(before.safeMetadata["questionId"], after.safeMetadata["questionId"])
            assertEquals("ANSWERED", after.rich!!.question!!.state)
        }
    }
}
