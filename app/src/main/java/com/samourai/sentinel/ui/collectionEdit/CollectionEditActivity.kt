package com.samourai.sentinel.ui.collectionEdit

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.activity.viewModels
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.repository.CollectionRepository
import com.samourai.sentinel.data.repository.TransactionsRepository
import com.samourai.sentinel.databinding.ActivityCollectionEditBinding
import com.samourai.sentinel.tor.EnumTorState
import com.samourai.sentinel.tor.SentinelTorManager
import com.samourai.sentinel.ui.SentinelActivity
import com.samourai.sentinel.ui.dojo.PubKeyRescanner
import com.samourai.sentinel.ui.electrum.DeepScanFlow
import com.samourai.sentinel.ui.fragments.AddNewPubKeyBottomSheet
import com.samourai.sentinel.ui.fragments.QRBottomSheetDialog
import com.samourai.sentinel.ui.home.HomeActivity
import com.samourai.sentinel.ui.utils.AndroidUtil
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.utils.showFloatingSnackBar
import com.samourai.sentinel.ui.views.alertWithInput
import com.samourai.sentinel.ui.views.confirm
import com.samourai.sentinel.util.AppUtil
import com.samourai.sentinel.util.apiScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import org.koin.java.KoinJavaComponent.inject


class CollectionEditActivity : SentinelActivity() {

    private var needCollectionRefresh = false
    private val repository: CollectionRepository by inject(CollectionRepository::class.java)
    private val prefs: PrefsUtil by inject(PrefsUtil::class.java)
    private val transactionsRepository: TransactionsRepository by inject(TransactionsRepository::class.java)
    private val viewModel: CollectionEditViewModel by viewModels()
    private val pubKeyAdapter: PubKeyAdapter = PubKeyAdapter()
    private lateinit var binding: ActivityCollectionEditBinding
    private var isEditNewPub = false
    private var editIndex: Int = -1
    private lateinit var newPubEdit: PubKeyModel
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    private var pressStartTime: Long = 0
    private var pressedX: Float = 0.0F
    private var pressedY: Float = 0.0F

    /**
     * Claimed only after the name validates, and held through a successful
     * save so a second tap cannot add the collection again. Released if
     * saving throws or nothing was written, so a failed attempt can be
     * retried. A blank name never claims it.
     */
    private var saveInFlight = false

    override fun onCreateAdmitted(savedInstanceState: Bundle?) {
        binding = ActivityCollectionEditBinding.inflate(layoutInflater)
        val view = binding.root
        setContentView(view)
        setSupportActionBar(binding.toolbarCollectionDetails)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        // #500: take the handoff only on the first admission. The
        // ViewModel survives an in-process recreation and already holds
        // the collection, the key list, and the name draft. A process
        // death builds a new ViewModel, so checkIntent runs again and the
        // spent token still degrades to the stored keys.
        if (!viewModel.isEditorAdmitted()) {
            viewModel.admitEditor()
            checkIntent()
        }


        viewModel.getCollection().observe(this) {
            // The name field is a draft. Writing each keystroke onto the
            // live collection published an unconfirmed name (Back could
            // not drop it; the next sync persisted it) and a Save that
            // re-emitted this LiveData rebound the screen mid-tap.
            // A recreation shows the draft captured with the activity,
            // not the stored label.
            val draft = viewModel.nameDraft()
            binding.collectionEdiText.setText(draft ?: it.collectionLabel.trimEnd())
            pubKeyAdapter.setIsImportFromWallet(it.isImportFromWallet)
            if (it.isImportFromWallet) {
                binding.addNewPubFab.visibility = View.GONE
            }
            setUpPubKeyList()
        }


        viewModel.getPubKeys().observe(this, Observer {
            pubKeyAdapter.update(it)
        })

        viewModel.message.observe(this, Observer {
            if (it != null) {
                if (it.isEmpty() || isFinishing) {
                    return@Observer
                }
                AndroidUtil.hideKeyboard(this)
                this@CollectionEditActivity.showFloatingSnackBar(
                    binding.collectionEdiText.parent as ViewGroup,
                    text = "Success", duration = Snackbar.LENGTH_LONG
                )
            }
        })

        binding.addNewPubFab.setOnClickListener {
            if (!AndroidUtil.isPermissionGranted(Manifest.permission.CAMERA, applicationContext)) {
                this.askCameraPermission()
            } else {
                if (AppUtil.getInstance(applicationContext).isOfflineMode
                    ||  SentinelTorManager.getTorState().state == EnumTorState.STARTING)
                    Toast.makeText(this, "No data connection. Please wait, then try again", Toast.LENGTH_LONG).show()
                else
                    showPubKeyBottomSheet()
            }
        }

        binding.collectionEditNestedScroll.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (scrollY > oldScrollY + 12 && binding.addNewPubFab.isExtended) {
                binding.addNewPubFab.hide()
            }
            if (scrollY < oldScrollY - 12 && !binding.addNewPubFab.isExtended) {
                binding.addNewPubFab.show()
                binding.addNewPubFab.extend()
            }
            if (scrollY == 0) {
                binding.addNewPubFab.show()
                binding.addNewPubFab.extend()
            }
        })

    }

    private fun checkIntent() {
        if (intent == null) {
            finish()
            return
        }
        if (intent.extras != null && intent.extras!!.containsKey("collection")) {
            val collectionModel = PubKeyCollection()
            collectionModel.collectionLabel = binding.collectionEdiText.text.toString()
            val model = intent.extras?.getString("collection")?.let { repository.findById(it) }
            if (model != null) {
                viewModel.setCollection(model)
                if (model.isImportFromWallet)
                    binding.addNewPubFab.visibility = View.GONE
                // Check if any new Public key is passed through intent
                // we will set last item as editable so the new Public key  will be shown in edit layout
                if (intent.extras!!.containsKey(EXTRA_PUBKEY_TOKEN)) {
                    // #484: only an opaque single-use token rides the Intent;
                    // the PubKeyModel comes from the process-local PubKeyRequests.
                    val newPubKey = PubKeyRequests.take(intent.extras?.getString(EXTRA_PUBKEY_TOKEN))?.pubKeyModel
                    if (newPubKey == null) {
                        // Spent token (activity recreated after process death)
                        // or stale Intent: degrade to the no-key view instead
                        // of crashing - the key can simply be added again.
                        viewModel.setPubKeys(model.pubs)
                        if (model.pubs.isNotEmpty()) {
                            pubKeyAdapter.setEditingPubKey(model.pubs[model.pubs.lastIndex].pubKey)
                        }
                        return
                    }

                    if (newPubKey?.pubKey?.let { model.getPubKey(it) } != null) {
                        this@CollectionEditActivity.showFloatingSnackBar(
                            binding.collectionDetailsRootLayout,
                            text = "Public key already exists in this collection",
                            duration = Snackbar.LENGTH_LONG
                        )
                        // #243: this early return used to leave the VM's key
                        // list unset - the screen rendered empty, a straight
                        // save was a silent no-op, and adding any key then
                        // saving REPLACED the collection's existing keys
                        // (repository.update published the scratch list).
                        // Load the existing keys like the no-key branch
                        // below, so the list stays on screen and a save
                        // keeps every existing key.
                        viewModel.setPubKeys(model.pubs)
                        return
                    }
                    if (intent.extras!!.containsKey("editIndex")) {
                        editIndex = intent.extras!!.getInt("editIndex")
                        isEditNewPub = true
                        newPubEdit = newPubKey!!
                    }
                    // #93: copy BEFORE the add - the old handoff mutated the
                    // findById-live list in place on the way into the VM.
                    viewModel.setPubKeys(ArrayList(model.pubs).apply { add(newPubKey!!) })
                    importWalletIfSegwit(newPubKey)
                } else {
                    viewModel.setPubKeys(model.pubs)
                    if (model.pubs.isNotEmpty()) {
                        pubKeyAdapter.setEditingPubKey(model.pubs[model.pubs.lastIndex].pubKey)
                    }
                }
            }
        } else {
            val collectionModel = PubKeyCollection()
            collectionModel.balance = 0
            collectionModel.collectionLabel = binding.collectionEdiText.text.toString()
            viewModel.setCollection(collectionModel)
            if (intent.extras!!.containsKey(EXTRA_PUBKEY_TOKEN)) {
                // #484: token handoff - see the collection branch above. A
                // spent or missing token leaves the VM empty, same as the
                // no-extra baseline.
                val newPubKey = PubKeyRequests.take(intent.extras?.getString(EXTRA_PUBKEY_TOKEN))?.pubKeyModel
                if (newPubKey != null) {
                    edit(newPubKey, 0)
                    needCollectionRefresh = true
                    viewModel.setPubKeys(arrayListOf(newPubKey))
                    importWalletIfSegwit(newPubKey)
                }
            }
        }

    }

    private fun importWalletIfSegwit(newPubKey: PubKeyModel?) {
        val apiService: ApiService by inject(ApiService::class.java)

        if (newPubKey != null) {
            viewModel.recordImportRequest()
            if (newPubKey.type == AddressTypes.ADDRESS) {
                apiScope.launch {
                    try {
                        apiService.importAddress(newPubKey.pubKey)
                    } catch (e: ApiService.ApiNotConfigured) {
                        notifyEndpointLost()
                    }
                }
            }
            else if (newPubKey.type == AddressTypes.BIP84 || newPubKey.type == AddressTypes.BIP49) {
                apiScope.launch {
                    try {
                        apiService.importXpub(newPubKey.pubKey, newPubKey.type!!.name)
                    } catch (e: ApiService.ApiNotConfigured) {
                        notifyEndpointLost()
                    }
                }
            }
            else {
                apiScope.launch {
                    try {
                        apiService.importXpub(newPubKey.pubKey, "44")
                    } catch (e: ApiService.ApiNotConfigured) {
                        notifyEndpointLost()
                    }
                }
            }
        }
    }

    /**
     * #125: the three launches above run on apiScope, which has no
     * CoroutineExceptionHandler (Scopes.kt:12), and ApiNotConfigured extends Throwable
     * (:364), so catch(Exception) could never intercept it - adding an xpub on an
     * unpaired install killed the process. Degrade to a Snackbar on Main, the channel
     * this screen already uses (:152, :216).
     */
    private suspend fun notifyEndpointLost() {
        Timber.e("Xpub import aborted: no API endpoint configured")
        withContext(Dispatchers.Main) {
            showFloatingSnackBar(
                binding.collectionDetailsRootLayout,
                text = "No API endpoint configured - pairing is required to import",
                duration = Snackbar.LENGTH_LONG
            )
        }
    }

    /**
     * The name field keeps focus after an edit, so the first Save tap is
     * also the tap that dismisses the keyboard. Clearing focus here, on
     * the same DOWN, lets that gesture reach the toolbar action. The
     * activity's adjustNothing mode keeps the hide from resizing the
     * window and cancelling the click.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) {
            val focused = currentFocus
            if (focused is EditText) {
                val rect = Rect()
                focused.getGlobalVisibleRect(rect)
                if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    focused.clearFocus()
                    AndroidUtil.hideKeyboard(this)
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun setUpPubKeyList() {
        val linearLayoutManager = LinearLayoutManager(this)
        linearLayoutManager.orientation = LinearLayoutManager.VERTICAL

        binding.pubKeyRecyclerView.apply {
            layoutManager = linearLayoutManager
            adapter = pubKeyAdapter
        }

        binding.pubKeyRecyclerView.addOnItemTouchListener(object :
            RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {

                fun  viewPubKey(pubKeyModel: PubKeyModel, position: Int){
                    val dialog =  QRBottomSheetDialog.newInstance(
                        pubKeyModel.pubKey,
                        pubKeyModel.label,
                        pubKeyModel.label,
                        secure = prefs.displaySecure!!,
                        collection = if (viewModel.getCollection().value!!.isImportFromWallet && position == 0) viewModel.getCollection().value else null
                    )
                    dialog.show(supportFragmentManager, dialog.tag)
                }

                fun pxToDp(px: Float): Float {
                    return px / resources.displayMetrics.density
                }

                fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float {
                    val dx = x1 - x2
                    val dy = y1 - y2
                    val distanceInPx = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                    return pxToDp(distanceInPx)
                }

                //Max allowed duration for a "click", in milliseconds.
                val MAX_CLICK_DURATION = 4000;
                //Max allowed distance to move during a "click", in DP.
                val MAX_CLICK_DISTANCE = 15;

                val childView: View? = rv.findChildViewUnder(e.x, e.y)
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        pressStartTime = System.currentTimeMillis()
                        pressedX = e.getX()
                        pressedY = e.getY()
                    }
                    MotionEvent.ACTION_UP -> {
                        val pressDuration = System.currentTimeMillis() - pressStartTime
                        if (pressDuration < MAX_CLICK_DURATION && distance(pressedX, pressedY, e.getX(), e.getY()) < MAX_CLICK_DISTANCE && childView != null) {
                            val position = rv.getChildAdapterPosition(childView)
                            if (position != RecyclerView.NO_POSITION && (e.x < 920)) {
                                viewPubKey(viewModel.getPubKeys().value!![position], position)
                            }
                        }
                    }
                }
                return false
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}

            override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
        })

        fun delete(index: Int, pubKeyModel: PubKeyModel){
            this.confirm(label = "Confirm",
                message = "Are you sure want to remove this public key ?",
                positiveText = "Yes",
                negativeText = "No",
                onConfirm = { confirmed ->
                    if (confirmed) {
                        val collection = viewModel.getCollection().value ?: return@confirm
                        // #93: index reads the VM's scratch - the screen's
                        // current state. The live collection's pubs is a
                        // frozen copy of the last save; an added-but-unsaved
                        // key would indexOf() to -1 and OOB here.
                        val pubs = viewModel.getPubKeys().value!!
                        apiScope.launch(context = Dispatchers.IO) {
                            transactionsRepository.removeTxsRelatedToPubKey(
                                pubs[pubs.indexOf(pubKeyModel)],
                                collection.id
                            )
                            needCollectionRefresh = true
                            withContext(Dispatchers.Main) {
                                setResult(Activity.RESULT_OK)
                            }
                            viewModel.removePubKey(pubs.indexOf(pubKeyModel))
                            pubKeyAdapter.update(viewModel.getPubKeys().value!!)
                            //TODO: find a better way to refresh the pubkey list
                            binding.pubKeyRecyclerView.post {
                                pubKeyAdapter.notifyItemRemoved(index)
                            }
                        }
                        try {
                        } catch (e: Exception) {
                            Timber.e("collection-edit %s", e.javaClass.simpleName)
                        }
                    }
                }
            )
        }

        pubKeyAdapter.setOnEditClickListener { i, pubKeyModel ->
            // Label -> action, so adding an entry can't shift the index mapping.
            val options = buildList<Pair<String, () -> Unit>> {
                if (!viewModel.getCollection().value!!.isImportFromWallet)
                    add("Edit" to { edit(pubKeyModel, i) })
                add("View Master Fingerprint" to { editFingerprint(pubKeyModel, i) })
                add(getString(R.string.rescan_xpub_title) to { confirmRescan(pubKeyModel) })
                // A loose address has no chains to walk.
                if (pubKeyModel.type != null && pubKeyModel.type != AddressTypes.ADDRESS)
                    add(getString(R.string.deep_scan_title) to { DeepScanFlow.start(this@CollectionEditActivity, pubKeyModel) })
                add("Delete" to { delete(i, pubKeyModel) })
            }
            MaterialAlertDialogBuilder(this)
                .setItems(
                    options.map { it.first }.toTypedArray()
                ) { _, which ->
                    options[which].second()
                }
                .setTitle(getString(R.string.options))
                .show()
        }

        if(isEditNewPub) {
            edit(newPubEdit, editIndex)
            isEditNewPub = false
        }
    }

    fun edit(pubKeyModel: PubKeyModel, i: Int){
        this.alertWithInput(
            label = "Public key label",
            onConfirm = {
                pubKeyModel.label = it
                viewModel.updateKey(i, pubKeyModel)
                pubKeyAdapter.notifyItemChanged(i)
            },
            isCancelable = false,
            maxLen = 30,
            labelEditText = "Label",
            value = pubKeyModel.label,
            buttonLabel = "Save",
            isEditable = !(viewModel.getCollection().value?.isImportFromWallet != null && viewModel.getCollection().value?.isImportFromWallet!!)
        )
    }

    fun editFingerprint(pubKeyModel: PubKeyModel, i: Int){
        this.alertWithInput(
            label = "Master Fingerprint",
            onConfirm = {
                pubKeyModel.fingerPrint = it
                viewModel.updateKey(i, pubKeyModel)
                pubKeyAdapter.notifyItemChanged(i)
            },
            isCancelable = true,
            maxLen = 8,
            labelEditText = "Fingerprint",
            value = pubKeyModel.fingerPrint.orEmpty(),
            buttonLabel = "Save",
            isEditable = viewModel.getCollection().value?.isImportFromWallet != true,
            helperWhenBlank = if (viewModel.getCollection().value?.isImportFromWallet != true) {
                getString(R.string.pubkey_fingerprint_missing_hint)
            } else {
                null
            },
        )
    }

    /**
     * "Rescan Xpub" for a single public key. The heavy lifting - privacy
     * warning, progress, and the refresh afterwards - lives in
     * [PubKeyRescanner] so every entry point behaves identically.
     */
    private fun confirmRescan(pubKeyModel: PubKeyModel) {
        val collectionId = viewModel.getCollection().value?.id
        PubKeyRescanner.confirmAndRescan(
            this,
            listOf(pubKeyModel),
            listOfNotNull(collectionId)
        )
    }

    override fun onDestroy() {
        if (needCollectionRefresh) {
            viewModel.getCollection().value?.id?.let {
                apiScope.launch {
                    transactionsRepository.fetchFromServer(it)
                }
            }
        }
        super.onDestroy()
    }


    private fun showPubKeyBottomSheet() {
        val bottomSheetFragment = AddNewPubKeyBottomSheet(secure = prefsUtil.displaySecure!!)
        bottomSheetFragment.setPubKeyListener {
            if (it != null) {
                val items: ArrayList<PubKeyModel> = arrayListOf()
                if (viewModel.getCollection().value?.getPubKey(it.pubKey) != null) {
                    this@CollectionEditActivity.showFloatingSnackBar(
                        binding.collectionDetailsRootLayout,
                        text = "Public key already exists in this collection",
                        duration = Snackbar.LENGTH_LONG
                    )
                } else {
                    //Add all existing public keys
                    viewModel.getPubKeys().value?.let { it1 -> items.addAll(it1) }
                    items.add(it)
                    needCollectionRefresh = true
                    pubKeyAdapter.setEditingPubKey(it.pubKey)
                    viewModel.setPubKeys(items)
                    edit(it, items.size-1)
                    importWalletIfSegwit(items.last())
                }

            }
        }
        bottomSheetFragment.show(supportFragmentManager, bottomSheetFragment.tag)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.saveCollectionMenuItem || item.itemId == android.R.id.home) {
            commitDraftAndClose()
        }
        else if (item.itemId == R.id.deleteCollection) {
            deleteCollection()
        }
        else
            return super.onOptionsItemSelected(item)
        return true
    }

    /**
     * One Save writes the draft name onto the live collection, persists
     * it, and leaves. Back never reaches this, so an unconfirmed name
     * stays in the field and is dropped with the screen. A blank name
     * is rejected and the screen stays, and Save can be tried again.
     * A second tap after a valid Save does not persist again.
     * RESULT_OK and finish happen only after an add or an update. If the
     * collection or the key list is not ready, or the write throws, the
     * screen stays open and the latch is released.
     */
    private fun commitDraftAndClose() {
        val draft = binding.collectionEdiText.text?.toString()?.trim().orEmpty()
        if (draft.isEmpty()) {
            this@CollectionEditActivity.showFloatingSnackBar(
                binding.collectionEdiText.parent as ViewGroup,
                text = "Please enter collection label",
                duration = Snackbar.LENGTH_SHORT
            )
            return
        }
        if (saveInFlight) return
        saveInFlight = true
        try {
            AndroidUtil.hideKeyboard(this)
            if (!viewModel.save(draft)) {
                saveInFlight = false
                return
            }
            val collection = viewModel.getCollection().value
            setResult(Activity.RESULT_OK, Intent().apply {
                val id = collection?.id.orEmpty()
                if (id.isNotEmpty()) putExtra("collection", id)
            })
            finish()
        } catch (failure: Throwable) {
            saveInFlight = false
            throw failure
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::binding.isInitialized) {
            viewModel.rememberNameDraft(binding.collectionEdiText.text?.toString().orEmpty())
        }
        super.onSaveInstanceState(outState)
    }

    private fun deleteCollection() {

        this.confirm(label = "Confirm",
            message = "Are you sure want to delete this Collection ?",
            positiveText = "Yes",
            negativeText = "No",
            onConfirm = { confirmed ->
                if (confirmed) {
                    val collection = viewModel.getCollection().value ?: return@confirm
                    CoroutineScope(Dispatchers.Default).launch {
                        val job = async { viewModel.removeCollection(collection.id) }
                        job.await()
                        withContext(Dispatchers.Main) {
                            job.invokeOnCompletion {
                                if (it == null) {
                                    Toast.makeText(
                                        applicationContext,
                                        "Collection removed",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    startActivity(Intent(
                                        this@CollectionEditActivity,
                                        HomeActivity::class.java
                                    ).apply {
                                        addFlags(
                                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                                        )
                                    })
                                    finish()
                                } else {
                                    Timber.e("collection-delete %s", it.javaClass.simpleName)
                                }
                            }
                        }
                    }
                }
            }
        )

    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.collection_details_menu, menu)
        return super.onCreateOptionsMenu(menu)
    }

    companion object {
        /** #484: the only pub-key extra this screen reads - an opaque token. */
        const val EXTRA_PUBKEY_TOKEN =
            "com.samourai.sentinel.ui.collectionEdit.CollectionEditActivity.PUBKEY_REQUEST"
    }
}
