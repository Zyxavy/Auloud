package app.auloud.player.tts

/** Only transient failures can justify rebuilding an engine automatically. */
enum class StreamFailure { Transient, Allocation, NativeLinkage }

/** Worker boundary. Cancellation of a retired synthesis is discarded by its generation check. */
internal inline fun <T> neuralOperation(
    onFailure: (StreamFailure) -> T,
    operation: () -> T,
): T = try {
    operation()
} catch (_: OutOfMemoryError) {
    onFailure(StreamFailure.Allocation)
} catch (_: UnsatisfiedLinkError) {
    onFailure(StreamFailure.NativeLinkage)
} catch (_: Exception) {
    onFailure(StreamFailure.Transient)
}
