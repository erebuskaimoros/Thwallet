package io.horizontalsystems.walletkit.modules.multiswap

import android.util.Log
import io.horizontalsystems.walletkit.core.App
import io.horizontalsystems.walletkit.core.Clearable
import io.horizontalsystems.walletkit.modules.multiswap.providers.IMultiSwapProvider
import io.horizontalsystems.walletkit.modules.multiswap.providers.MultiSwapProviderRegistry
import io.horizontalsystems.walletkit.modules.multiswap.providers.SwapSuspensionIndex
import io.horizontalsystems.walletkit.modules.multiswap.providers.USwapProvider
import io.horizontalsystems.marketkit.models.Token
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.math.BigDecimal
import java.util.UUID

class SwapQuoteService(
    // Callers with restricted execution capabilities (e.g. smart accounts that
    // can only broadcast a subset of providers) pass their own set.
    private val allProviders: List<IMultiSwapProvider> = MultiSwapProviderRegistry.allProviders,
    private val suspensionsFlow: StateFlow<SwapSuspensionIndex> = App.swapProviderInfoManager.suspensionsFlow,
    private val syncSuspensions: suspend () -> Unit = { App.swapProviderInfoManager.sync() },
) : Clearable {
    private val tag = "SwapQuoteService"

    private var amountIn: BigDecimal? = null
    private var tokenIn: Token? = null
    private var tokenOut: Token? = null
    private var quoting = false
    private var quotes: List<SwapProviderQuote> = listOf()
    private var preferredProvider: IMultiSwapProvider? = null
    private var error: Throwable? = null
    private var quote: SwapProviderQuote? = null

    private val _stateFlow = MutableStateFlow(
        State(
            amountIn = amountIn,
            tokenIn = tokenIn,
            tokenOut = tokenOut,
            quoting = quoting,
            quotes = quotes,
            preferredProvider = preferredProvider,
            quote = quote,
            error = error,
        )
    )
    val stateFlow = _stateFlow.asStateFlow()

    private var coroutineScope = CoroutineScope(Dispatchers.Default)
    private var quotingJob: Job? = null
    // Cancelling a quotation is cooperative: one whose fetch has already returned still runs its
    // publication. The generation it was started under tells it that it has been superseded, and
    // the lock keeps that check and its writes from interleaving with the next quotation's reset.
    private val publishLock = Any()
    private var quotationGeneration = 0
    private var startProvidersJob: Job? = null

    // One X-Session-Id per swap session so /v3/rate, /v3/preview, /v3/commit, and /v3/signed
    // correlate cleanly; rotated once a swap completes (direct or via recipient page).
    @Volatile
    private var sessionId: String = UUID.randomUUID().toString()

    fun startNewSession() {
        sessionId = UUID.randomUUID().toString()
    }

    internal fun currentSessionId(): String = sessionId

    fun start() {
        startNewSession()

        // Read before the sync is launched, so an index landing before the collector subscribes
        // still reads as a change rather than arriving as the collector's own first value.
        val startingSuspensions = suspensionsFlow.value

        val initialQuotation = launchGuarded("initial quotation") {
            startProviders()
            runQuotation()
        }

        launchGuarded("suspension sync") {
            syncSuspensions()
        }

        launchGuarded("suspension updates") {
            // Waiting for the first quotation: re-running it before the providers have started
            // would quote against a registry that supports nothing yet and surface "no supported
            // provider" for as long as the startup takes.
            initialQuotation.join()

            // A sync that only changes which PAIRS a provider may serve leaves the token
            // selection untouched, so this is the only thing that re-runs quotation for it. Not
            // silent: the visible quotes may name a provider that has just been suspended, and
            // the index only emits when it actually changed, so the refresh is rare.
            suspensionsFlow
                .dropWhile { it == startingSuspensions }
                .collect {
                    try {
                        runQuotation()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // Caught per emission, not just at the launch: the collector is the only
                        // path back from a suspension change, so it has to outlive a failed run.
                        Log.e(tag, "error on re-quoting after a suspension change", e)
                    }
                }
        }
    }

    override fun clear() {
        coroutineScope.cancel()
    }

    /**
     * The service scope is not a supervisor, so an exception escaping any one of these coroutines
     * would cancel the others with it — the sync collector included.
     */
    private fun launchGuarded(what: String, block: suspend CoroutineScope.() -> Unit) =
        coroutineScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(tag, "error on $what", e)
            }
        }

    fun restart(onRestart: () -> Unit) {
        startProvidersJob?.cancel()
        startProvidersJob = coroutineScope.launch {
            startProviders()
            onRestart()
        }
    }

    private suspend fun CoroutineScope.startProviders() {
        allProviders.map { provider ->
            async {
                try {
                    provider.start()
                } catch (e: Throwable) {
                    Log.e(tag, "error on starting ${provider.id}", e)
                }
            }
        }.awaitAll()
    }

    private fun emitState() {
        val snapshot = synchronized(publishLock) {
            State(
                amountIn = amountIn,
                tokenIn = tokenIn,
                tokenOut = tokenOut,
                quoting = quoting,
                quotes = quotes,
                preferredProvider = preferredProvider,
                quote = quote,
                error = error,
            )
        }
        _stateFlow.update { snapshot }
    }

    private fun runQuotation(silent: Boolean = false) {
        quotingJob?.cancel()
        val generation = synchronized(publishLock) {
            quoting = false
            quotes = listOf()
            quote = null
            error = null
            ++quotationGeneration
        }

        if (!silent) {
            emitState()
        }

        val tokenIn = tokenIn
        val tokenOut = tokenOut
        val amountIn = amountIn

        if (tokenIn != null && tokenOut != null) {
            // Read once, here: quotation runs from both the main thread and the sync collector, so
            // the flow's own atomic read is what keeps the two from seeing different indexes.
            val suspensions = suspensionsFlow.value

            val supportedProviders = allProviders.filter { provider ->
                // Checked here, in the one place every provider passes through, rather than inside
                // each `supports` implementation.
                !suspensions.isSuspended(provider.id, tokenIn, tokenOut) &&
                    provider.supports(tokenIn, tokenOut)
            }

            if (supportedProviders.isEmpty()) {
                val updated = synchronized(publishLock) {
                    if (generation != quotationGeneration) return@synchronized false
                    error = NoSupportedSwapProvider()
                    true
                }
                if (updated) emitState()
            } else if (amountIn != null && amountIn > BigDecimal.ZERO) {
                if (!silent) {
                    val updated = synchronized(publishLock) {
                        if (generation != quotationGeneration) return@synchronized false
                        quoting = true
                        true
                    }
                    if (updated) emitState()
                }

                val currentSessionId = sessionId
                quotingJob = coroutineScope.launch {
                    val fetchedQuotes = fetchQuotes(supportedProviders, tokenIn, tokenOut, amountIn, currentSessionId)

                    val published = synchronized(publishLock) {
                        if (generation != quotationGeneration) return@synchronized false

                        quotes = fetchedQuotes

                        if (preferredProvider != null && quotes.none { it.provider == preferredProvider }) {
                            preferredProvider = null
                        }

                        if (quotes.isEmpty()) {
                            error = SwapRouteNotFound()
                        } else {
                            quote = preferredProvider
                                ?.let { provider -> quotes.find { it.provider == provider } }
                                ?: quotes.firstOrNull()
                        }

                        quoting = false
                        true
                    }
                    if (published) emitState()
                }
            }
        }
    }

    private suspend fun fetchQuotes(
        supportedProviders: List<IMultiSwapProvider>,
        tokenIn: Token,
        tokenOut: Token,
        amountIn: BigDecimal,
        sessionId: String,
    ): List<SwapProviderQuote> = fetchQuotes(
        supportedProviders = supportedProviders,
        tokenIn = tokenIn,
        tokenOut = tokenOut,
        amountIn = amountIn,
        batchTimeoutMs = BATCH_QUOTE_TIMEOUT_MS,
        directTimeoutMs = DIRECT_QUOTE_TIMEOUT_MS,
        sessionId = sessionId,
    )

    fun setAmount(v: BigDecimal?) {
        if (amountIn == v) return

        amountIn = v
        preferredProvider = null

        runQuotation()
    }

    fun setTokenIn(token: Token) {
        if (tokenIn == token) return

        preferredProvider = null
        if (tokenOut == token) {
            // selected token is already on the other side, swap places instead of clearing it
            tokenOut = tokenIn
        }
        tokenIn = token

        runQuotation()
    }

    fun setTokenOut(token: Token) {
        if (tokenOut == token) return

        preferredProvider = null
        if (tokenIn == token) {
            // selected token is already on the other side, swap places instead of clearing it
            tokenIn = tokenOut
        }
        tokenOut = token

        runQuotation()
    }

    fun switchPairs() {
        val tmpTokenIn = tokenIn

        tokenIn = tokenOut
        tokenOut = tmpTokenIn

        amountIn = quote?.amountOut

        runQuotation()
    }

    fun selectQuote(quote: SwapProviderQuote) {
        synchronized(publishLock) {
            preferredProvider = quote.provider
            this.quote = quote
        }

        emitState()
    }

    fun reQuote() {
        runQuotation(silent = true)
    }

    fun onActionStarted(quote: SwapProviderQuote?) {
        synchronized(publishLock) {
            preferredProvider = quote?.provider
        }
    }

    fun onActionCompleted() {
        runQuotation()
    }

    data class State(
        val amountIn: BigDecimal?,
        val tokenIn: Token?,
        val tokenOut: Token?,
        val quoting: Boolean,
        val quotes: List<SwapProviderQuote>,
        val preferredProvider: IMultiSwapProvider?,
        val quote: SwapProviderQuote?,
        val error: Throwable?,
    )

    companion object {
        private const val TAG = "SwapQuoteService"
        private const val DIRECT_QUOTE_TIMEOUT_MS = 5_000L
        private const val BATCH_QUOTE_TIMEOUT_MS = 10_000L

        internal suspend fun fetchQuotes(
            supportedProviders: List<IMultiSwapProvider>,
            tokenIn: Token,
            tokenOut: Token,
            amountIn: BigDecimal,
            batchTimeoutMs: Long = BATCH_QUOTE_TIMEOUT_MS,
            directTimeoutMs: Long = DIRECT_QUOTE_TIMEOUT_MS,
            sessionId: String = UUID.randomUUID().toString(),
        ): List<SwapProviderQuote> = coroutineScope {
            val uSwapProviders = supportedProviders.filterIsInstance<USwapProvider>()
            val otherProviders = supportedProviders.filterNot { it is USwapProvider }

            // Batch aggregator providers sharing the same (sellAsset, buyAsset, chainId) into a
            // single POST /v3/rate call so we stay well within the 60 req/min IP rate limit.
            val rateBatches = USwapProvider.groupRateBatches(uSwapProviders, tokenIn, tokenOut)

            val batchJobs = rateBatches.map { (batchKey, providers) ->
                async {
                    try {
                        withTimeoutOrNull(batchTimeoutMs) {
                            USwapProvider.fetchBatchQuotes(
                                providers = providers,
                                batchKey = batchKey,
                                tokenIn = tokenIn,
                                tokenOut = tokenOut,
                                amountIn = amountIn,
                                sessionId = sessionId,
                            )
                        } ?: run {
                            val ids = providers.joinToString(",") { it.id }
                            runCatching { Log.w(TAG, "fetchBatchQuotesTimeout: [$ids]") }
                            emptyList()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        val ids = providers.joinToString(",") { it.id }
                        runCatching { Log.e(TAG, "fetchBatchQuotesError: [$ids]", e) }
                        emptyList()
                    }
                }
            }

            val otherJobs = otherProviders.map { provider ->
                async {
                    try {
                        withTimeoutOrNull(directTimeoutMs) {
                            val quote = provider.fetchQuote(tokenIn, tokenOut, amountIn)
                            listOf(SwapProviderQuote(provider = provider, swapQuote = quote))
                        } ?: run {
                            runCatching { Log.w(TAG, "fetchQuoteTimeout: ${provider.id}") }
                            emptyList()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        runCatching { Log.e(TAG, "fetchQuoteError: ${provider.id}", e) }
                        emptyList()
                    }
                }
            }

            (batchJobs + otherJobs)
                .awaitAll()
                .flatten()
                .sortedByDescending { it.amountOut }
        }
    }
}
