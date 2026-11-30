package com.omnidocs.app.ui.screens.ocr

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.omnidocs.app.ocr.OcrBlock
import com.omnidocs.app.ocr.OcrHtmlBuilder
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

private const val TAG = "OcrScreen"

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun OcrScreen(
    onTextExtracted: (String) -> Unit,
    onNavigateBack: () -> Unit,
    onOcrExtractedWithProvenance: (text: String, imageUrl: String?, blocksJson: String) -> Unit = { text, _, _ ->
        onTextExtracted(text)
    },
    viewModel: OcrViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val recognizedText by viewModel.recognizedText.collectAsState()
    val recognizedBlocks by viewModel.recognizedBlocks.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val selectedImageUri by viewModel.selectedImageUri.collectAsState()
    val ocrLanguage by viewModel.ocrLanguage.collectAsState()
    val translationTarget by viewModel.translationTarget.collectAsState()
    val translatedText by viewModel.translatedText.collectAsState()
    val ocrError by viewModel.ocrError.collectAsState()
    val originalText by viewModel.originalText.collectAsState()
    val batchProgress by viewModel.batchProgress.collectAsState()
    var showLiveCamera by remember { mutableStateOf(false) }
    var liveDetectedText by remember { mutableStateOf("") }
    var liveDetectedHtml by remember { mutableStateOf("") }
    var isFrozen by remember { mutableStateOf(false) }
    var hasCaptured by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val cameraPermissionState = rememberPermissionState(Manifest.permission.CAMERA)

    LaunchedEffect(isFrozen) {
        if (!isFrozen) {
            hasCaptured = false
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let {
            viewModel.setImageUri(it)
            viewModel.recognizeTextFromImage(it)
        }
    }

    val batchGalleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(10)
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.batchRecognizeText(uris)
        }
    }

    val takePictureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview()
    ) { bitmap ->
        bitmap?.let {
            viewModel.recognizeTextFromBitmap(it)
        }
    }

    val documentScannerClient = remember {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(10)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(options)
    }

    val documentScannerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            val pageUris = scanResult?.pages?.map { it.imageUri }.orEmpty()
            if (pageUris.size == 1) {
                val pageUri = pageUris.first()
                viewModel.setImageUri(pageUri)
                viewModel.recognizeTextFromImage(pageUri)
            } else if (pageUris.size > 1) {
                viewModel.setImageUri(pageUris.first())
                viewModel.batchRecognizeText(pageUris)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("OCR Scanner") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (showLiveCamera) {
                LiveCameraOcrView(
                    onTextDetected = { text, html ->
                        liveDetectedText = text
                        liveDetectedHtml = html
                        hasCaptured = true
                    },
                    isFrozen = isFrozen,
                    language = ocrLanguage,
                    recognizeFromMediaImage = { image, rotation ->
                        viewModel.recognizeFromMediaImage(image, rotation)
                    },
                    hasCaptured = hasCaptured,
                    ocrBlocks = recognizedBlocks
                )

                Spacer(modifier = Modifier.height(12.dp))

                // Freeze/Capture button
                Button(
                    onClick = {
                        isFrozen = !isFrozen
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isFrozen) MaterialTheme.colorScheme.secondary
                        else MaterialTheme.colorScheme.primary
                    )
                ) {
                    Icon(
                        if (isFrozen) Icons.Default.PlayArrow else Icons.Default.Pause,
                        null
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(if (isFrozen) "Resume Camera" else "Freeze & Capture")
                }

                Spacer(modifier = Modifier.height(12.dp))

                if (liveDetectedText.isNotEmpty()) {
                    OutlinedTextField(
                        value = liveDetectedText,
                        onValueChange = { liveDetectedText = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp),
                        placeholder = { Text("Detected text...") }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            showLiveCamera = false
                            isFrozen = false
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Cancel")
                    }
                    Button(
                        onClick = {
                            val htmlOut = if (liveDetectedHtml.isNotEmpty()) {
                                liveDetectedHtml
                            } else {
                                OcrHtmlBuilder.fromPlainText(liveDetectedText)
                            }
                            if (htmlOut.isNotEmpty()) {
                                onOcrExtractedWithProvenance(
                                    htmlOut,
                                    selectedImageUri?.toString(),
                                    viewModel.buildBlocksJson()
                                )
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = liveDetectedText.isNotEmpty()
                    ) {
                        Icon(Icons.Default.Check, null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Use Text")
                    }
                }
            } else {
                selectedImageUri?.let { uri ->
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(uri)
                            .size(800)
                            .crossfade(true)
                            .build(),
                        contentDescription = "Selected image",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                            .clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.Crop
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                }

                // OCR Language selector — dropdown dialog
                var showOcrLangPicker by remember { mutableStateOf(false) }
                val ocrLangNames = mapOf(
                    "auto" to "Auto-detect",
                    "en" to "English",
                    "zh" to "Chinese",
                    "ja" to "Japanese",
                    "ko" to "Korean",
                    "ar" to "Arabic",
                    "hi" to "Hindi (Devanagari)",
                    "ru" to "Russian (Cyrillic)"
                )
                val currentOcrLangName = ocrLangNames[ocrLanguage] ?: ocrLanguage

                Text("OCR Language:", style = MaterialTheme.typography.labelMedium)
                Spacer(modifier = Modifier.height(4.dp))
                FilterChip(
                    selected = true,
                    onClick = { showOcrLangPicker = true },
                    label = {
                        Text(
                            currentOcrLangName,
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    trailingIcon = {
                        Icon(
                            Icons.Default.ArrowDropDown,
                            contentDescription = "Select language",
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                if (showOcrLangPicker) {
                    AlertDialog(
                        onDismissRequest = { showOcrLangPicker = false },
                        title = { Text("OCR Language") },
                        text = {
                            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                                ocrLangNames.forEach { (code, name) ->
                                    ListItem(
                                        headlineContent = { Text(name) },
                                        leadingContent = {
                                            RadioButton(
                                                selected = ocrLanguage == code,
                                                onClick = {
                                                    viewModel.setOcrLanguage(code)
                                                    showOcrLangPicker = false
                                                }
                                            )
                                        },
                                        modifier = Modifier.clickable {
                                            viewModel.setOcrLanguage(code)
                                            showOcrLangPicker = false
                                        }
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { showOcrLangPicker = false }) {
                                Text("Cancel")
                            }
                        }
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Translation target selector — compact dropdown
                var showLangPicker by remember { mutableStateOf(false) }
                val langs = viewModel.supportedLanguages
                val currentLangName = translationTarget?.let { langs[it] } ?: "None"

                Text("Translate to:", style = MaterialTheme.typography.labelMedium)
                Spacer(modifier = Modifier.height(4.dp))
                FilterChip(
                    selected = translationTarget != null,
                    onClick = { showLangPicker = true },
                    label = {
                        Text(
                            currentLangName,
                            style = MaterialTheme.typography.labelSmall
                        )
                    },
                    trailingIcon = {
                        Icon(
                            Icons.Default.ArrowDropDown,
                            contentDescription = "Select language",
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                if (showLangPicker) {
                    AlertDialog(
                        onDismissRequest = { showLangPicker = false },
                        title = { Text("Translate to") },
                        text = {
                            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                                // None option
                                ListItem(
                                    headlineContent = { Text("None") },
                                    leadingContent = {
                                        RadioButton(
                                            selected = translationTarget == null,
                                            onClick = {
                                                viewModel.setTranslationTarget(null)
                                                showLangPicker = false
                                            }
                                        )
                                    },
                                    modifier = Modifier.clickable {
                                        viewModel.setTranslationTarget(null)
                                        showLangPicker = false
                                    }
                                )
                                langs.forEach { (code, name) ->
                                    ListItem(
                                        headlineContent = { Text(name) },
                                        leadingContent = {
                                            RadioButton(
                                                selected = translationTarget == code,
                                                onClick = {
                                                    viewModel.setTranslationTarget(code)
                                                    showLangPicker = false
                                                }
                                            )
                                        },
                                        modifier = Modifier.clickable {
                                            viewModel.setTranslationTarget(code)
                                            showLangPicker = false
                                        }
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { showLangPicker = false }) {
                                Text("Cancel")
                            }
                        }
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { galleryLauncher.launch("image/*") },
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Icon(Icons.Default.PhotoLibrary, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Gallery", style = MaterialTheme.typography.labelMedium)
                    }

                    Button(
                        onClick = {
                            if (cameraPermissionState.status.isGranted) {
                                takePictureLauncher.launch(null)
                            } else {
                                cameraPermissionState.launchPermissionRequest()
                            }
                        },
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Icon(Icons.Default.CameraAlt, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Picture", style = MaterialTheme.typography.labelMedium)
                    }

                    Button(
                        onClick = {
                            if (cameraPermissionState.status.isGranted) {
                                showLiveCamera = true
                                liveDetectedText = ""
                                liveDetectedHtml = ""
                                isFrozen = false
                                hasCaptured = false
                            } else {
                                cameraPermissionState.launchPermissionRequest()
                            }
                        },
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Icon(Icons.Default.Videocam, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Live OCR", style = MaterialTheme.typography.labelMedium)
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // ML Kit Document Scanner (auto edge detection, perspective crop, multi-page)
                Button(
                    onClick = {
                        val activity = context.findActivity()
                        if (activity == null) {
                            scope.launch {
                                snackbarHostState.showSnackbar("Unable to launch document scanner")
                            }
                            return@Button
                        }
                        documentScannerClient.getStartScanIntent(activity)
                            .addOnSuccessListener { intentSender ->
                                documentScannerLauncher.launch(
                                    IntentSenderRequest.Builder(intentSender).build()
                                )
                            }
                            .addOnFailureListener { e ->
                                Log.w(TAG, "Document scanner unavailable", e)
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        "Document scanner unavailable: ${e.message ?: "Play Services required"}"
                                    )
                                }
                            }
                    },
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Icon(Icons.Default.DocumentScanner, null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Smart Document Scan (Auto Crop)", style = MaterialTheme.typography.labelMedium)
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Batch scan button
                OutlinedButton(
                    onClick = { batchGalleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) {
                    Icon(Icons.Default.Collections, null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Batch Scan (Multiple Images)", style = MaterialTheme.typography.labelMedium)
                }

                Spacer(modifier = Modifier.height(24.dp))

                if (isLoading) {
                    if (batchProgress != null) {
                        val (current, total) = batchProgress!!
                        LinearProgressIndicator(
                            progress = { current.toFloat() / total },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Processing image $current of $total...")
                    } else {
                        CircularProgressIndicator()
                        Spacer(modifier = Modifier.height(16.dp))
                        Text("Recognizing text...")
                    }
                }

                ocrError?.let { error ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = error,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                if (recognizedText.isNotEmpty()) {
                    // Word count and confidence info
                    val wordCount = recognizedText.split("\\s+".toRegex()).filter { it.isNotEmpty() }.size
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Recognized Text:",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "$wordCount words",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))

                    OutlinedTextField(
                        value = recognizedText,
                        onValueChange = { viewModel.updateRecognizedText(it) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        placeholder = { Text("Recognized text will appear here...") }
                    )

                    // Show translated text if available
                    if (translatedText.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Translated (${translationTarget?.uppercase()}):",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        OutlinedTextField(
                            value = translatedText,
                            onValueChange = {},
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(100.dp),
                            readOnly = true,
                            placeholder = { Text("Translation will appear here...") }
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // Action buttons row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // Copy button
                        OutlinedButton(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = ClipData.newPlainText("OCR Text", recognizedText)
                                clipboard.setPrimaryClip(clip)
                                scope.launch {
                                    snackbarHostState.showSnackbar("Text copied to clipboard")
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Copy", style = MaterialTheme.typography.labelMedium)
                        }

                        // Reset button (only show if text was edited)
                        if (recognizedText != originalText) {
                            OutlinedButton(
                                onClick = { viewModel.resetToOriginal() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Refresh, null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Reset", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        // Use text button
                        Button(
                            onClick = {
                                val textToShow = if (translatedText.isNotEmpty()) translatedText else recognizedText
                                val html = viewModel.recognizedHtml.value
                                val finalHtml = if (html.isNotEmpty() && translatedText.isEmpty()) {
                                    html
                                } else {
                                    OcrHtmlBuilder.fromPlainText(textToShow)
                                }
                                onOcrExtractedWithProvenance(
                                    finalHtml,
                                    selectedImageUri?.toString(),
                                    viewModel.buildBlocksJson()
                                )
                            },
                            modifier = Modifier.weight(1.5f)
                        ) {
                            Icon(Icons.Default.Check, null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(if (translatedText.isNotEmpty()) "Use Translated" else "Use Text")
                        }
                    }
                }
            }
        }
    }
}

@androidx.annotation.OptIn(ExperimentalGetImage::class)
@Composable
fun LiveCameraOcrView(
    onTextDetected: (String, String) -> Unit,
    isFrozen: Boolean,
    language: String,
    recognizeFromMediaImage: (android.media.Image, Int) -> Pair<String, String>?,
    hasCaptured: Boolean,
    ocrBlocks: List<OcrBlock> = emptyList()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    // Store camera provider so it can be unbound in DisposableEffect
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    // Keep Compose state that always reflects the latest flags.
    // The AndroidView factory runs once and captures variables by reference;
    // rememberUpdatedState ensures the analyzer lambda reads the current value.
    val currentIsFrozen by rememberUpdatedState(isFrozen)
    val currentHasCaptured by rememberUpdatedState(hasCaptured)

    DisposableEffect(Unit) {
        onDispose {
            cameraProviderRef?.unbindAll()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(300.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
    ) {
        // Camera preview
        AndroidView(
            factory = { ctx ->
                val previewView = PreviewView(ctx)
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)

                val imageAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetResolution(android.util.Size(640, 480))
                    .build()

                val analysisExecutor = Executors.newSingleThreadExecutor()

                imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    if (!currentIsFrozen || currentHasCaptured) {
                        imageProxy.close()
                        return@setAnalyzer
                    }

                    try {
                        val mediaImage = imageProxy.image
                        if (mediaImage != null) {
                            val rotation = imageProxy.imageInfo.rotationDegrees
                            Log.d(TAG, "Analyzer: frozen frame ${mediaImage.width}x${mediaImage.height} rot=$rotation")
                            val result = recognizeFromMediaImage(mediaImage, rotation)
                            if (result != null) {
                                val (text, html) = result
                                scope.launch {
                                    withContext(kotlinx.coroutines.Dispatchers.Main) {
                                        onTextDetected(text, html)
                                    }
                                }
                            }
                        } else {
                            Log.w(TAG, "Analyzer: imageProxy.image is null")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Analyzer: OCR error", e)
                    } finally {
                        imageProxy.close()
                    }
                }

                cameraProviderFuture.addListener({
                    val cameraProvider = cameraProviderFuture.get()
                    cameraProviderRef = cameraProvider
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }

                    try {
                        cameraProvider.unbindAll()
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            imageAnalysis
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Camera binding failed", e)
                    }
                }, ContextCompat.getMainExecutor(ctx))

                previewView
            },
            modifier = Modifier.fillMaxSize()
        )

        // Bounding box overlay
        LiveCameraOverlay(
            blocks = ocrBlocks,
            modifier = Modifier.fillMaxSize()
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
