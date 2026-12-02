package com.example.buypilot

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.buypilot.flow.FlowIntentConfig
import com.example.buypilot.flow.FlowRun
import com.example.buypilot.flow.WebViewPageDriver
import com.example.buypilot.flow.buildFlow
import com.example.buypilot.flow.runFlowUntilStop
import com.example.buypilot.flow.supplyStoredRetryCvv
import com.example.buypilot.integration.S6SaveCallbacks
import com.example.buypilot.integration.createS6SaveCallbacks
import com.example.buypilot.storage.PickupGroup
import com.example.buypilot.storage.ProductGroup
import com.example.buypilot.storage.WorkingCopy
import com.example.buypilot.integration.FileProfileBackend
import com.example.buypilot.integration.ProfileManagementActivity
import com.example.buypilot.payment.CardSession
import com.example.buypilot.payment.CvvTopUpScreen
import com.example.buypilot.payment.PaymentInputScreen
import com.example.buypilot.state.GlobalState
import com.example.buypilot.state.PurchaseStep
import com.example.buypilot.state.StepOutcome
import com.example.buypilot.storage.AndroidKeystoreCrypto
import com.example.buypilot.storage.ProfileRepository
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Flow host (post-merge flow layer) — replaces the P1
 * skeleton's bare machine with the wired S1–S9 flow.
 *
 * What this Activity does:
 * - Builds the complete flow via buildFlow(): S1–S9 handlers
 *   registered into one StateMachine, driven through a
 *   WebViewPageDriver bound to the WebView below. Buttons map
 *   to flow operations: Start / Run / Pause / Resume / Cancel
 *   (the machine still owns every transition).
 * - The run configuration comes from Intent extras
 *   (FlowIntentConfig — supplied by the launcher). With no
 *   complete configuration the flow is not built and no run
 *   can start: this host invents no product, price or
 *   summary.
 * - The WebView loads NOTHING itself: no URL is preset and
 *   no navigation is performed by the app (D-01 route
 *   discipline). JavaScript is ENABLED because the page
 *   driver works by observing/acting on the live page's UI
 *   (this reverses the P1 placeholder's JS-off stance, which
 *   belonged to a shell with no driver). The driver's
 *   WebViewClient is installed so HTTP 541 is tracked.
 * - S6 execution: when the flow reaches S6, this window
 *   shows the S6 input UI in place of the WebView — the full
 *   PaymentInputScreen on the manual path, or the CVV-only
 *   CvvTopUpScreen on the stored path — writing into the
 *   same CardSession the flow handlers read. FLAG_SECURE is
 *   set on this window while S6 is shown and cleared after.
 *   The S6 screen's save-as-profile callbacks ARE passed
 *   here when the run config carries product/pickup groups
 *   (S6SaveCallbacks factory): the button appears only on
 *   the manual path, only on explicit tap + name confirm
 *   (D-47), with the D-50 warning shown first when the
 *   store is empty; on Saved the continuation stashes the
 *   WorkingCopy + S6 clocks in the flow state and resumes,
 *   so the run continues via the stored path. With no
 *   groups in the config the callbacks are null and the
 *   button stays hidden — this host never invents groups
 *   and never auto-saves.
 * - Flow execution runs on a background executor (the
 *   WebView driver blocks on page evaluation and must never
 *   run on the UI thread); UI state is refreshed afterwards.
 *
 * (b) TEST BUILD (D-87) — S7 OPEN FOR THIS BUILD ONLY:
 * startFlow passes s7Unlocked = true so the machine enters
 * S7 on the real page. The product default
 * PRODUCT_S7_UNLOCKED stays false and the formal product is
 * untouched; this override lives only in this CI-copy test
 * build. S8 is overwritten with a permanent Pause stub (see
 * startFlow) so the test build can never submit.
 *
 * NOT done here: no automatic deletion of anything (D-35 —
 * the state core has no clear callback at all); combination
 * management entry launches ProfileManagementActivity, as
 * before.
 *
 * This file is Android source, NOT compiled or run in this
 * environment (no Android SDK / device — the standing
 * uncompiled boundary).
 */
class MainActivity : ComponentActivity() {

    private val session = CardSession()

    private val repository: ProfileRepository by lazy {
        ProfileRepository(
            FileProfileBackend(filesDir),
            AndroidKeystoreCrypto(),
            { UUID.randomUUID().toString() },
        )
    }

    private var driver: WebViewPageDriver? = null
    private var flowRun: FlowRun? = null
    private val flowExecutor = Executors.newSingleThreadExecutor()

    private var snapshotText by mutableStateOf("未開始")
    private var atS6 by mutableStateOf(false)
    private var storedPath by mutableStateOf(false)

    /**
     * Run product/pickup groups for the S6 save button
     * (from the run config; null when the launcher did not
     * supply them, in which case the button stays hidden).
     */
    private var runProductGroup: ProductGroup? = null
    private var runPickupGroup: PickupGroup? = null

    /**
     * S6 save callbacks (D-47/D-54), or null when the run
     * config carries no groups. Built from the accepted
     * S6SaveCallbacks factory: the button appears only on
     * explicit user tap + name confirm (D-47), the D-50
     * Keystore warning is shown by the screen when the
     * store is empty (isFirstSave), and on Saved the
     * continuation stashes the WorkingCopy + S6 clocks in
     * the flow state and resumes, so the run continues
     * via the stored path (S6 Advance branch / S7 stored
     * branch keyed on the stashed copy). The factory never
     * invents groups and this host never auto-saves: run
     * input, filling, submit success/refusal never reach
     * saveProfile.
     */
    private fun s6SaveCallbacks(): S6SaveCallbacks? {
        val product = runProductGroup ?: return null
        val pickup = runPickupGroup ?: return null
        return createS6SaveCallbacks(
            repository, product, pickup, session,
        ) { copy, abs, idle ->
            val run = flowRun
            if (run != null) {
                run.state.storedWorkingCopy = copy
                run.state.storedAbsoluteElapsedMs = abs
                run.state.storedIdleElapsedMs = idle
                resumeFlow()
            }
        }
    }

    /**
     * S7 retry input is offered only for retryable stops
     * (D-63): never after an E16 read-back mismatch (hard
     * stop), never after the retry limit, and never for
     * page-state stops that re-input cannot fix.
     */
    private var atS7RetryInput by mutableStateOf(false)
    private var retryErrorText by mutableStateOf<String?>(null)

    // Device-verification build only (Kenneth approved
    // 2026-11-16): in-app run setup, because no external
    // launcher / D-28 trigger exists on the device yet.
    // NOT product behaviour.
    private var configIntent: Intent? = null
    private var hostWebView: WebView? = null
    private var vUrl by mutableStateOf("file:///android_asset/entry.html")
    private var vProductKey by mutableStateOf("iphone-test")
    private var vStores by mutableStateOf("apm")
    private var vTotalText by mutableStateOf("測試總額 HK$0")
    private var vPickupText by mutableStateOf("apm 取貨（測試）")
    private var vModel by mutableStateOf("iPhone")
    private var vColour by mutableStateOf("White")
    private var vCapacity by mutableStateOf("512GB")
    private var vQuantity by mutableStateOf("1")
    private var vPickupName by mutableStateOf("Test User")
    private var vPickupPhone by mutableStateOf("90000000")
    private var vPickupEmail by mutableStateOf("test@example.com")
    private var verificationMessage by mutableStateOf<String?>(null)

    private fun effectiveIntent(): Intent = configIntent ?: intent

    private fun applyVerificationConfig() {
        val cfg = Intent().apply {
            putExtra(FlowIntentConfig.EXTRA_PRODUCT_KEY, vProductKey)
            putExtra(
                FlowIntentConfig.EXTRA_STORES,
                vStores.split(",").map { it.trim() }
                    .filter { it.isNotEmpty() }.toTypedArray(),
            )
            putExtra(FlowIntentConfig.EXTRA_SUMMARY_TOTAL_TEXT, vTotalText)
            putExtra(FlowIntentConfig.EXTRA_SUMMARY_PICKUP_TEXT, vPickupText)
            putExtra(FlowIntentConfig.EXTRA_MODEL, vModel)
            putExtra(FlowIntentConfig.EXTRA_COLOUR, vColour)
            putExtra(FlowIntentConfig.EXTRA_CAPACITY, vCapacity)
            putExtra(
                FlowIntentConfig.EXTRA_GROUP_QUANTITY,
                vQuantity.toIntOrNull() ?: 0,
            )
            putExtra(FlowIntentConfig.EXTRA_METHOD, "pickup")
            putExtra(FlowIntentConfig.EXTRA_PICKUP_NAME, vPickupName)
            putExtra(FlowIntentConfig.EXTRA_PICKUP_PHONE, vPickupPhone)
            putExtra(FlowIntentConfig.EXTRA_PICKUP_EMAIL, vPickupEmail)
        }
        configIntent = cfg
        verificationMessage =
            if (FlowIntentConfig.fromIntent(cfg) != null) {
                "設定已建立：可撳「開始」再撳「執行」"
            } else {
                "設定唔完整：檢查必填欄"
            }
        refresh()
    }



    private fun refresh() {
        val run = flowRun
        if (run == null) {
            snapshotText = if (FlowIntentConfig.fromIntent(effectiveIntent()) == null) {
                "未有執行設定（Intent 未帶齊 FlowConfig extras）— 未能建立流程"
            } else {
                "未開始"
            }
            atS6 = false
            return
        }
        val machine = run.machine
        val snap = machine.snapshot()
        snapshotText = "步驟 ${snap.step.code}｜全域 ${snap.global ?: "未開始"}" +
            "｜已提交 ${snap.submitted}｜需重驗 ${snap.needsRevalidation}" +
            "｜完成 ${snap.isComplete}｜S7 解鎖 ${snap.s7Unlocked}" +
            "\n最後原因 ${machine.lastReason ?: "—"}" +
            "\n事件 ${machine.eventLog.takeLast(5).joinToString("；")}"
        atS6 = snap.step == PurchaseStep.S6_PAYMENT_INPUT && !snap.isComplete
        storedPath = run.state.selectedProfileId != null
        // FLAG_SECURE covers every card-input window here (S6
        // input and S7 retry input alike); set below once
        // atS7RetryInput is computed.
        // D-63 retry input: offered at a STOPPED S7 with
        // attempts left, a retryable reason, and no usable
        // data left (stored copy consumed, or manual session
        // cleared). Data still present -> the 執行 button
        // resumes directly without re-input.
        val s7Retryable = snap.step == PurchaseStep.S7_PAYMENT_FILL &&
            snap.global == GlobalState.STOPPED &&
            run.state.s7Attempts < 3 &&
            machine.lastReason !in NON_RETRYABLE_S7_REASONS
        atS7RetryInput = s7Retryable && (
            (storedPath && run.state.storedWorkingCopy == null) ||
                (!storedPath && !(session.isActive && session.hasAllFields()))
            )
        if (s7Retryable) {
            snapshotText += if (atS7RetryInput) {
                "\n可重試（第 ${run.state.s7Attempts + 1} 次，上限 3 次）：請重新輸入後繼續"
            } else {
                "\n可重試（第 ${run.state.s7Attempts + 1} 次，上限 3 次）：按「繼續」直接重試"
            }
        }
        retryErrorText?.let { snapshotText += "\n$it" }
        if (atS6 || atS7RetryInput) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun runFlowAsync() {
        val run = flowRun ?: return
        flowExecutor.execute {
            runFlowUntilStop(run)
            runOnUiThread { refresh() }
        }
    }

    private fun startFlow() {
        val config = FlowIntentConfig.fromIntent(effectiveIntent()) ?: run {
            refresh()
            return
        }
        val pageDriver = driver ?: run {
            refresh()
            return
        }
        flowRun?.state?.storedWorkingCopy?.close()
        runProductGroup = config.productGroup
        runPickupGroup = config.pickupGroup
        val run = buildFlow(
            driver = pageDriver,
            config = config,
            session = session,
            repository = repository,
            // D-87 T1: test build only — unlock S7 in this
            // CI-copy test build so the (b) test can fill the
            // real page. The product default
            // PRODUCT_S7_UNLOCKED stays false; the formal
            // product is untouched.
            s7Unlocked = true,
        )
        flowRun = run
        // D-87 T2: this test build must never submit. Overwrite
        // the S8 handler registered by buildFlow with a permanent
        // Pause stub — S8 can never dispatch, S9 is unreachable.
        // Re-applied on every startFlow(): a fresh machine is
        // built each time, and the stub stays for the whole run.
        run.machine.registerHandler(PurchaseStep.S8_SUBMIT_CONFIRM) { _ ->
            StepOutcome.Pause("TEST_BUILD_NO_SUBMIT")
        }
        run.machine.start()
        refresh()
        runFlowAsync()
    }

    private fun resumeFlow() {
        val machine = flowRun?.machine ?: return
        when (machine.globalState) {
            GlobalState.STOPPED -> machine.resumeFromStopped()
            GlobalState.WAITING -> machine.resumeFromWaiting()
            else -> Unit
        }
        refresh()
        runFlowAsync()
    }

    override fun onDestroy() {
        flowRun?.state?.storedWorkingCopy?.close()
        session.clear(CardSession.ClearTrigger.SESSION_ENDED)
        flowExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refresh()
        setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(snapshotText)
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    Button(onClick = { startFlow() }) { Text("開始") }
                    Button(onClick = { runFlowAsync() }) { Text("執行") }
                    Button(onClick = {
                        flowRun?.machine?.pause("USER_PAUSE")
                        refresh()
                    }) { Text("暫停") }
                    Button(onClick = { resumeFlow() }) { Text("繼續") }
                    Button(onClick = {
                        flowRun?.machine?.cancel()
                        refresh()
                    }) { Text("取消") }
                    Button(onClick = {
                        startActivity(
                            Intent(this@MainActivity, ProfileManagementActivity::class.java),
                        )
                    }) { Text("組合管理") }
                }
                // S6 save callbacks (null when the run config
                // carries no groups: the save button then
                // stays hidden, exactly as the screen's
                // default). Computed once per composition;
                // the continuation reads flowRun fresh.
                val saveCallbacks = s6SaveCallbacks()
                if (atS6) {
                    // S6 step execution in this window (FLAG_SECURE
                    // set by refresh()): manual path = full input;
                    // stored path = CVV top-up only (D-46).
                    if (storedPath) {
                        CvvTopUpScreen(
                            session = session,
                            onReady = { resumeFlow() },
                        )
                    } else {
                        PaymentInputScreen(
                            session = session,
                            onReady = { resumeFlow() },
                            onCancel = {
                                flowRun?.machine?.cancel()
                                refresh()
                            },
                            onSessionCleared = { refresh() },
                            onSaveProfile = saveCallbacks?.onSaveProfile,
                            isFirstSave = saveCallbacks?.isFirstSave ?: { false },
                            onSavedWithWorkingCopy =
                                saveCallbacks?.onSavedWithWorkingCopy,
                        )
                    }
                } else if (atS7RetryInput) {
                    // D-63 retry input in this window (FLAG_SECURE
                    // set by refresh()): stored path tops up the
                    // CVV only and re-materializes; manual path
                    // re-enters all 3 fields. A failed retry
                    // supply reports an error instead of
                    // executing with no data.
                    if (storedPath) {
                        CvvTopUpScreen(
                            session = session,
                            onReady = {
                                val run = flowRun
                                if (run != null &&
                                    supplyStoredRetryCvv(run, session, repository)
                                ) {
                                    retryErrorText = null
                                    resumeFlow()
                                } else {
                                    retryErrorText =
                                        "重試載入失敗：組合解密唔到或已被刪除，請取消後重新開始。"
                                    refresh()
                                }
                            },
                        )
                    } else {
                        PaymentInputScreen(
                            session = session,
                            onReady = { resumeFlow() },
                            onCancel = {
                                flowRun?.machine?.cancel()
                                refresh()
                            },
                            onSessionCleared = { refresh() },
                            onSaveProfile = saveCallbacks?.onSaveProfile,
                            isFirstSave = saveCallbacks?.isFirstSave ?: { false },
                            onSavedWithWorkingCopy =
                                saveCallbacks?.onSavedWithWorkingCopy,
                        )
                    }
                } else {
                    Column {
                        Text("裝置驗證設定（假資料）")
                        OutlinedTextField(value = vUrl, onValueChange = { vUrl = it }, label = { Text("頁面網址") })
                        Button(onClick = { hostWebView?.loadUrl(vUrl) }) { Text("載入頁面") }
                        OutlinedTextField(value = vProductKey, onValueChange = { vProductKey = it }, label = { Text("product_key") })
                        OutlinedTextField(value = vStores, onValueChange = { vStores = it }, label = { Text("stores（逗號分隔）") })
                        OutlinedTextField(value = vTotalText, onValueChange = { vTotalText = it }, label = { Text("summary_total_text") })
                        OutlinedTextField(value = vPickupText, onValueChange = { vPickupText = it }, label = { Text("summary_pickup_text") })
                        OutlinedTextField(value = vModel, onValueChange = { vModel = it }, label = { Text("model") })
                        OutlinedTextField(value = vColour, onValueChange = { vColour = it }, label = { Text("colour") })
                        OutlinedTextField(value = vCapacity, onValueChange = { vCapacity = it }, label = { Text("capacity") })
                        OutlinedTextField(value = vQuantity, onValueChange = { vQuantity = it }, label = { Text("group_quantity") })
                        OutlinedTextField(value = vPickupName, onValueChange = { vPickupName = it }, label = { Text("pickup_name") })
                        OutlinedTextField(value = vPickupPhone, onValueChange = { vPickupPhone = it }, label = { Text("pickup_phone") })
                        OutlinedTextField(value = vPickupEmail, onValueChange = { vPickupEmail = it }, label = { Text("pickup_email") })
                        Button(onClick = { applyVerificationConfig() }) { Text("建立設定") }
                        verificationMessage?.let { Text(it) }
                    }
                    AndroidView(modifier = Modifier.height(300.dp), factory = { context ->
                        WebView(context).apply {
                            hostWebView = this
                            // Device finding (Redmi Note 8 Pro,
                            // 2026-11-16): a hardware-accelerated
                            // WebView whites out the whole window
                            // on this device; the software layer
                            // renders. Keep software rendering.
                            setLayerType(
                                android.view.View.LAYER_TYPE_SOFTWARE,
                                null,
                            )
                            settings.javaScriptEnabled = true
                            val pageDriver = WebViewPageDriver(this)
                            driver = pageDriver
                            webViewClient = pageDriver.webViewClient
                        }
                    })
                }
            }
        }
    }

    companion object {
        /**
         * Product default for the S7 gate: LOCKED. Opening it
         * is Kenneth's decision, not this host's (see class
         * doc). Test machines pass true to buildFlow directly.
         */
        const val PRODUCT_S7_UNLOCKED: Boolean = false

        private val NON_RETRYABLE_S7_REASONS = setOf(
            "READBACK_MISMATCH",
            "S7_RETRY_LIMIT_EXCEEDED",
            "SOLD_OUT",
            "PAGE_STATE_MISMATCH",
            "S7_LOCKED",
        )
    }
}
