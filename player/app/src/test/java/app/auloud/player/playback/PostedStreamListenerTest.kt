package app.auloud.player.playback

import app.auloud.player.tts.StreamFailure
import app.auloud.player.tts.StreamTtsListener
import org.junit.Assert.assertEquals
import org.junit.Test

class PostedStreamListenerTest {

    private val queue = ArrayDeque<Runnable>()
    private val seen = mutableListOf<String>()
    private val delegate = object : StreamTtsListener {
        override fun onStart(utteranceId: String) { seen += "start:$utteranceId" }
        override fun onDone(utteranceId: String) { seen += "done:$utteranceId" }
        override fun onError(utteranceId: String, failure: StreamFailure) { seen += "error:$utteranceId:$failure" }
    }
    private val listener = PostedStreamListener({ queue.addLast(it) }, delegate)

    @Test
    fun callbacksDoNotRunOnTheCallingThreadUntilPosted() {
        listener.onStart("a")
        listener.onDone("a")
        listener.onError("b", StreamFailure.Allocation)
        assertEquals(emptyList<String>(), seen)
    }

    @Test
    fun postedCallbacksRunInArrivalOrder() {
        listener.onStart("a")
        listener.onDone("a")
        listener.onError("b", StreamFailure.Allocation)
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(listOf("start:a", "done:a", "error:b:Allocation"), seen)
    }
}
