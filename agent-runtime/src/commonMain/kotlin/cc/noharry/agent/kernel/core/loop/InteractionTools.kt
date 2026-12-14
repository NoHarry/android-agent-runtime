@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.kernel.core.loop

import cc.noharry.agent.spi.model.ModelTool

internal const val ASK_ASYNC = "ask_async"

internal val INTERACTION_TOOLS = listOf(
    ModelTool(
        ASK_ASYNC,
        """{
      "type":"object","additionalProperties":false,"required":["questions"],
      "description":"Ask optional clarification questions without stopping this run, only when meaningful independent work remains to do meanwhile. Returns question IDs immediately; answers arrive as new user messages. Continue working immediately without waiting, polling, or repeating unanswered questions. Unanswered questions expire when the run finishes, so finish after the independent work. If nothing useful can be done before the answer, use ask instead. No reply must not block task completion: state assumptions for optional preferences and skip/report actions missing required input or approval. A suggestion is not user approval.",
      "properties":{"questions":{"type":"array","description":"One to three self-contained questions. Work continues without waiting for replies.","minItems":1,"maxItems":3,"items":{
        "type":"object","additionalProperties":false,"required":["title"],"properties":{
          "title":{"type":"string","description":"The complete question shown to the user.","minLength":1,"maxLength":4096},
          "options":{"type":"array","description":"Optional suggested answers; free text is always allowed. Options are never submitted automatically.","minItems":1,"maxItems":8,"items":{"type":"string","minLength":1,"maxLength":512}}
        }
      }}}
    }""".trimIndent(),
    ),
)
