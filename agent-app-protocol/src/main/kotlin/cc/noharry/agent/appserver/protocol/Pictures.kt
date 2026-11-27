package cc.noharry.agent.appserver.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import kotlinx.serialization.Serializable

/** A saved picture's reference, as a tool or a report returned it. */
@Serializable
data class PictureReadParams(val reference: String)

/** The original image bytes as base64, or null when its conversation or picture is gone. */
@Serializable
data class PictureReadResult(val base64: String? = null, val mediaType: String? = null)

/** Saved pictures are read through the server, whether their bytes live in the log or in a legacy folder. */
object PictureRequests {
    val READ = RequestMethod("pictures/read", PictureReadParams.serializer(), PictureReadResult.serializer())
}
