package com.omnidocs.app.ui.navigation

import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.compose.ui.Alignment
import com.omnidocs.app.ui.agent.AgentJobsScreen
import com.omnidocs.app.ui.screens.auth.AuthScreen
import com.omnidocs.app.ui.screens.ask.AskNotesScreen
import com.omnidocs.app.ui.screens.editor.EditorScreen
import com.omnidocs.app.ui.screens.feed.FeedScreen
import com.omnidocs.app.ui.screens.graph.GraphScreen
import com.omnidocs.app.ui.screens.home.HomeScreen
import com.omnidocs.app.ui.screens.localchat.LocalChatScreen
import com.omnidocs.app.ui.screens.ocr.OcrScreen
import com.omnidocs.app.ui.screens.privacy.PrivacyDashboardScreen
import com.omnidocs.app.ui.screens.recordings.RecordingsScreen
import com.omnidocs.app.ui.screens.settings.SettingsScreen
import com.omnidocs.app.ui.screens.settings.PrivacySettingsScreen
import com.omnidocs.app.ui.screens.study.StudyScreen
import com.omnidocs.app.ui.screens.tasks.TaskListScreen
import com.omnidocs.app.ui.screens.voice.VoiceCaptureOverlay
import com.omnidocs.app.ui.screens.welcome.WelcomeScreen
import com.omnidocs.app.ui.theme.MotionTokens
import com.omnidocs.app.ui.theme.screenEnterTransition
import com.omnidocs.app.ui.theme.screenExitTransition
import com.omnidocs.app.ui.theme.screenPopEnterTransition
import com.omnidocs.app.ui.theme.screenPopExitTransition

sealed class Screen(val route: String) {
    object Welcome : Screen("welcome")
    object Home : Screen("home")
    object Editor : Screen("editor?noteId={noteId}&highlight={highlight}&templateId={templateId}") {
        fun createRoute(noteId: String? = null, highlight: String? = null, templateId: String? = null): String {
            val params = mutableListOf<String>()
            if (noteId != null) params.add("noteId=${android.net.Uri.encode(noteId)}")
            if (highlight != null) params.add("highlight=${android.net.Uri.encode(highlight)}")
            if (templateId != null) params.add("templateId=${android.net.Uri.encode(templateId)}")
            return if (params.isEmpty()) "editor" else "editor?" + params.joinToString("&")
        }
    }
    object Ocr : Screen("ocr")
    object Settings : Screen("settings")
    object Feed : Screen("feed")
    object Auth : Screen("auth")
    object Voice : Screen("voice")
    object Graph : Screen("graph")
    object Tasks : Screen("tasks")
    object Privacy : Screen("privacy")
    object Recordings : Screen("recordings")
    object Ask : Screen("ask")
    object AgentJobs : Screen("agent_jobs")
    object PrivacyDashboard : Screen("privacy_dashboard")
    object Study : Screen("study?noteId={noteId}") {
        fun createRoute(noteId: String? = null): String {
            return if (noteId != null) "study?noteId=${android.net.Uri.encode(noteId)}" else "study"
        }
    }
    object LocalChat : Screen("local_chat")
}

@Composable
fun NotesNavHost(
    navController: NavHostController = rememberNavController(),
    startDestination: String = Screen.Home.route,
    pendingQuickAction: String? = null,
    onConsumeQuickAction: () -> Unit = {},
    pendingSharePayload: com.omnidocs.app.ShareIntentPayload? = null,
    onConsumeSharePayload: () -> Unit = {}
) {
    androidx.compose.runtime.LaunchedEffect(pendingQuickAction) {
        val action = pendingQuickAction ?: return@LaunchedEffect
        onConsumeQuickAction()
        when {
            action == "new_note" -> navController.navigate(Screen.Editor.createRoute(templateId = "blank"))
            action == "voice_capture" -> navController.navigate(Screen.Voice.route)
            action == "ocr_scan" -> navController.navigate(Screen.Ocr.route)
            action == "ask" -> navController.navigate(Screen.Ask.route)
            action == "study" -> navController.navigate(Screen.Study.createRoute(null))
            action == "tasks" -> navController.navigate(Screen.Tasks.route)
            action.startsWith("open_note:") -> {
                val noteId = action.removePrefix("open_note:")
                navController.navigate(Screen.Editor.createRoute(noteId = noteId))
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = startDestination
    ) {
        composable(
            route = Screen.Welcome.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            WelcomeScreen(
                onFinish = {
                    navController.navigate(Screen.Home.route) {
                        popUpTo(Screen.Welcome.route) { inclusive = true }
                    }
                }
            )
        }

        composable(
            route = Screen.Home.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            HomeScreen(
                pendingSharePayload = pendingSharePayload,
                onConsumeSharePayload = onConsumeSharePayload,
                onNoteClick = { noteId, highlight ->
                    navController.navigate(Screen.Editor.createRoute(noteId, highlight))
                },
                onNewNote = {
                    navController.navigate(Screen.Editor.createRoute())
                },
                onNewNoteWithTemplate = { templateId ->
                    navController.navigate(Screen.Editor.createRoute(templateId = templateId))
                },
                onSettingsClick = {
                    navController.navigate(Screen.Settings.route)
                },
                onFeedClick = {
                    navController.navigate(Screen.Feed.route)
                },
                onVoiceCapture = {
                    navController.navigate(Screen.Voice.route)
                },
                onGraphClick = {
                    navController.navigate(Screen.Graph.route)
                },
                onTasksClick = {
                    navController.navigate(Screen.Tasks.route)
                },
                onRecordingsClick = {
                    navController.navigate(Screen.Recordings.route)
                },
                onAskNotesClick = {
                    navController.navigate(Screen.Ask.route)
                },
                onScanDoc = {
                    navController.navigate(Screen.Ocr.route)
                },
                onStudyClick = {
                    navController.navigate(Screen.Study.createRoute(null))
                },
                onLocalChatClick = {
                    navController.navigate(Screen.LocalChat.route)
                },
                onWelcomeClick = {
                    navController.navigate(Screen.Welcome.route)
                }
            )
        }

        composable(
            route = Screen.Voice.route,
            enterTransition = { slideInVertically(initialOffsetY = { it }) + fadeIn() },
            exitTransition = { slideOutVertically(targetOffsetY = { it }) + fadeOut() },
            popEnterTransition = { slideInVertically(initialOffsetY = { it }) + fadeIn() },
            popExitTransition = { slideOutVertically(targetOffsetY = { it }) + fadeOut() }
        ) {
            VoiceCaptureOverlay(
                onNoteCreated = { noteId ->
                    navController.popBackStack()
                    navController.navigate(Screen.Editor.createRoute(noteId))
                },
                onDismiss = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.Graph.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            GraphScreen(
                onNavigateBack = { navController.popBackStack() },
                onNodeTap = { noteId -> navController.navigate(Screen.Editor.createRoute(noteId)) },
                navController = navController
            )
        }

        composable(
            route = Screen.Editor.route,
            arguments = listOf(
                navArgument("noteId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("highlight") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("templateId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            ),
            enterTransition = {
                fadeIn(animationSpec = tween(MotionTokens.DURATION_MS)) +
                    expandVertically(
                        animationSpec = tween(MotionTokens.DURATION_MS),
                        expandFrom = Alignment.Top
                    )
            },
            exitTransition = {
                fadeOut(animationSpec = tween(300)) +
                    shrinkVertically(
                        animationSpec = tween(300),
                        shrinkTowards = Alignment.Top
                    )
            },
            popEnterTransition = {
                fadeIn(animationSpec = tween(MotionTokens.DURATION_MS)) +
                    expandVertically(
                        animationSpec = tween(MotionTokens.DURATION_MS),
                        expandFrom = Alignment.Top
                    )
            },
            popExitTransition = {
                fadeOut(animationSpec = tween(300)) +
                    shrinkVertically(
                        animationSpec = tween(300),
                        shrinkTowards = Alignment.Top
                    )
            }
        ) { backStackEntry ->
            val noteId = backStackEntry.arguments?.getString("noteId")
            val highlight = backStackEntry.arguments?.getString("highlight")
            val templateId = backStackEntry.arguments?.getString("templateId")
            EditorScreen(
                noteId = noteId,
                highlightText = highlight,
                templateId = templateId,
                onNavigateBack = {
                    navController.popBackStack()
                },
                onOcrClick = {
                    navController.navigate(Screen.Ocr.route)
                },
                onStudyClick = { id ->
                    navController.navigate(Screen.Study.createRoute(id))
                },
                navController = navController
            )
        }

        composable(
            route = Screen.Ocr.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            OcrScreen(
                onTextExtracted = { text ->
                    val prevRoute = navController.previousBackStackEntry?.destination?.route
                    if (prevRoute?.startsWith("editor") == true) {
                        navController.previousBackStackEntry
                            ?.savedStateHandle
                            ?.set("ocrText", text)
                        navController.popBackStack()
                    } else {
                        navController.popBackStack()
                        navController.navigate(Screen.Editor.createRoute(templateId = "blank"))
                        navController.currentBackStackEntry
                            ?.savedStateHandle
                            ?.set("ocrText", text)
                    }
                },
                onOcrExtractedWithProvenance = { text, imageUrl, blocksJson ->
                    val prevRoute = navController.previousBackStackEntry?.destination?.route
                    if (prevRoute?.startsWith("editor") == true) {
                        navController.previousBackStackEntry?.savedStateHandle?.apply {
                            set("ocrText", text)
                            if (imageUrl != null) set("ocrImageUrl", imageUrl)
                            if (blocksJson.isNotBlank() && blocksJson != "[]") set("ocrBlocksJson", blocksJson)
                        }
                        navController.popBackStack()
                    } else {
                        navController.popBackStack()
                        navController.navigate(Screen.Editor.createRoute(templateId = "blank"))
                        navController.currentBackStackEntry?.savedStateHandle?.apply {
                            set("ocrText", text)
                            if (imageUrl != null) set("ocrImageUrl", imageUrl)
                            if (blocksJson.isNotBlank() && blocksJson != "[]") set("ocrBlocksJson", blocksJson)
                        }
                    }
                },
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }

        composable(
            route = Screen.Settings.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) { backStackEntry ->
            SettingsScreen(
                onNavigateBack = {
                    navController.popBackStack()
                },
                onFeedClick = {
                    navController.navigate(Screen.Feed.route)
                },
                onAuthClick = {
                    navController.navigate(Screen.Auth.route)
                },
                onPrivacyClick = {
                    navController.navigate(Screen.Privacy.route)
                },
                onAgentJobsClick = {
                    navController.navigate(Screen.AgentJobs.route)
                },
                onLocalChatClick = {
                    navController.navigate(Screen.LocalChat.route)
                },
                onWelcomeClick = {
                    navController.navigate(Screen.Welcome.route)
                },
                lifecycleOwner = backStackEntry
            )
        }

        composable(
            route = Screen.Feed.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            FeedScreen(
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }

        composable(
            route = Screen.Auth.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            AuthScreen(
                onAuthSuccess = {
                    navController.popBackStack()
                },
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }

        composable(
            route = Screen.Tasks.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            TaskListScreen(
                onNoteClick = { noteId -> navController.navigate(Screen.Editor.createRoute(noteId)) },
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.Privacy.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            PrivacySettingsScreen(
                onBack = { navController.popBackStack() },
                onDashboardClick = { navController.navigate(Screen.PrivacyDashboard.route) }
            )
        }

        composable(
            route = Screen.Recordings.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            RecordingsScreen(
                onBack = { navController.popBackStack() },
                onNoteClick = { noteId -> navController.navigate(Screen.Editor.createRoute(noteId)) },
                onRecordClick = { navController.navigate(Screen.Voice.route) }
            )
        }

        composable(
            route = Screen.Ask.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            AskNotesScreen(
                onNavigateBack = { navController.popBackStack() },
                onSourceClick = { noteId, snippet ->
                    navController.navigate(Screen.Editor.createRoute(noteId, snippet))
                }
            )
        }

        composable(
            route = Screen.AgentJobs.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            AgentJobsScreen(
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.PrivacyDashboard.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            PrivacyDashboardScreen(
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.Study.route,
            arguments = listOf(
                navArgument("noteId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            ),
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            StudyScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.LocalChat.route,
            enterTransition = { screenEnterTransition() },
            exitTransition = { screenExitTransition() },
            popEnterTransition = { screenPopEnterTransition() },
            popExitTransition = { screenPopExitTransition() }
        ) {
            LocalChatScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }
    }
}

