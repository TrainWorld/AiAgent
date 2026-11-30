package com.arm.aichat

import com.arm.aichat.InferenceEngine.State
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Interface defining the core LLM inference operations.
 */
interface InferenceEngine {
    /**
     * Current state of the inference engine
     */
    val state: StateFlow<State>

    /**
     * Load a model from the given path.
     *
     * @throws UnsupportedArchitectureException if model architecture not supported
     */
    suspend fun loadModel(pathToModel: String)

    /**
     * Sends a system prompt to the loaded model
     */
    suspend fun setSystemPrompt(systemPrompt: String)

    /**
     * Sends a user prompt to the loaded model and returns a Flow of generated tokens.
     */
    fun sendUserPrompt(message: String, predictLength: Int = DEFAULT_PREDICT_LENGTH): Flow<String>

    /**
     * Runs a benchmark with the specified parameters.
     */
    suspend fun bench(pp: Int, tg: Int, pl: Int, nr: Int = 1): String

    /**
     * Unloads the currently loaded model.
     */
    fun cleanUp()

    /**
     * Cleans up resources when the engine is no longer needed.
     */
    fun destroy()

    /**
     * Stops the current text generation process.
     * The engine state will transition back to [State.ModelReady].
     */
    fun stopGeneration()

    /**
     * Update inference parameters. Takes effect on next model reload or immediately for temperature.
     *
     * @param temperature Sampling temperature (0.0 - 2.0)
     * @param contextSize Context window size in tokens
     * @param nThreads Number of inference threads (0 = auto)
     */
    fun setParams(temperature: Float, contextSize: Int, nThreads: Int)

    /**
     * Switch the active KV Cache sequence ID (instant, no model reload).
     */
    fun switchSeqId(seqId: Int)

    /**
     * Release KV Cache slots for the given sequence ID.
     */
    fun removeSeqId(seqId: Int)

    /**
     * Reset KV Cache and state for the given sequence ID.
     */
    fun resetSeqId(seqId: Int)

    /**
     * Replay a session's stored chat history into the KV Cache of [seqId].
     * Activates [seqId], clears its prior state, then prefills each (role, content)
     * pair in order so the model "remembers" the conversation after a cold start /
     * model reload. Suspends until the replay (llama_decode) completes.
     */
    suspend fun replayHistory(seqId: Int, roles: Array<String>, contents: Array<String>)

    /**
     * States of the inference engine
     */
    sealed class State {
        object Uninitialized : State()
        object Initializing : State()
        object Initialized : State()

        object LoadingModel : State()
        object UnloadingModel : State()
        object ModelReady : State()

        object Benchmarking : State()
        object ProcessingSystemPrompt : State()
        object ProcessingUserPrompt : State()

        object Generating : State()

        data class Error(val exception: Exception) : State()
    }

    companion object {
        const val DEFAULT_PREDICT_LENGTH = 1024
    }
}

val State.isUninterruptible
    get() = this is State.Initializing ||
        this is State.LoadingModel ||
        this is State.UnloadingModel ||
        this is State.Benchmarking ||
        this is State.ProcessingSystemPrompt ||
        this is State.ProcessingUserPrompt

val State.isModelLoaded: Boolean
    get() = this is State.ModelReady ||
        this is State.Benchmarking ||
        this is State.ProcessingSystemPrompt ||
        this is State.ProcessingUserPrompt ||
        this is State.Generating

class UnsupportedArchitectureException : Exception()
