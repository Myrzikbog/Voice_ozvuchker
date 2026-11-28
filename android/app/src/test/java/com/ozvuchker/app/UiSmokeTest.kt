package com.ozvuchker.app

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import com.ozvuchker.app.data.Line
import com.ozvuchker.app.data.Player
import com.ozvuchker.app.data.Processing
import com.ozvuchker.app.data.RenderResult
import com.ozvuchker.app.data.Room
import com.ozvuchker.app.data.Status
import com.ozvuchker.app.data.Take
import com.ozvuchker.app.data.VideoInfo
import com.ozvuchker.app.ui.App
import com.ozvuchker.app.ui.HomeScreen
import com.ozvuchker.app.ui.LineEditorFields
import com.ozvuchker.app.ui.OzvuchkerTheme
import com.ozvuchker.app.ui.RoomScreen
import com.ozvuchker.app.ui.SettingsDialog
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Каждый экран отрисовывается без падений и показывает главное. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h1400dp-mdpi")
class UiSmokeTest {

    @get:Rule
    val compose = createComposeRule()

    private val players = listOf(Player("p1", "Хост"), Player("p2", "Вася", ready = true))
    private val lines = listOf(
        Line("l1", 1000, 2500, "Привет, друг!", "p1"),
        Line("l2", 3000, 4200, "Как дела?", "p2"),
        Line("l3", 5000, 6000, "", null),
    )

    private fun room(status: String, me: String = "p1") = Room(
        code = "ABCD",
        hostId = "p1",
        status = status,
        players = players,
        video = VideoInfo(durationMs = 10_000, width = 1280, height = 720, voicesRemoved = true, linesDetected = true, practiceVersion = 1),
        lines = lines,
        takes = mapOf("l1" to Take("p1", 900, 2000)),
        processing = Processing("separate", 0.4, "Убираю голоса"),
        result = RenderResult(version = 5, durationMs = 10_000, takesUsed = 1),
        me = me,
    )

    private fun vm() = AppViewModel(RuntimeEnvironment.getApplication())

    private fun show(content: @Composable () -> Unit) {
        compose.setContent { OzvuchkerTheme { Surface { content() } } }
        compose.waitForIdle()
    }

    private fun assertText(text: String) {
        val found = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        assertTrue("на экране нет текста «$text»", found)
    }

    @Test
    fun appStartsOnHome() {
        val vm = vm()
        show { App(vm) }
        assertText("Озвучкер")
        assertText("Создать комнату")
        assertText("Как играть")
    }

    @Test
    fun home() {
        val vm = vm()
        show { HomeScreen(vm) }
        assertText("Адрес сервера")
        assertText("Код комнаты")
    }

    @Test
    fun lobbyForHost() {
        val vm = vm()
        show { RoomScreen(vm, room(Status.LOBBY)) }
        assertText("ABCD")
        assertText("Выбрать видео из галереи")
        assertText("Русский")
        assertText("Вася")
    }

    @Test
    fun lobbyForGuest() {
        val vm = vm()
        show { RoomScreen(vm, room(Status.LOBBY, me = "p2")) }
        assertText("Ждём, пока хост выберет видео")
    }

    @Test
    fun processing() {
        val vm = vm()
        show { RoomScreen(vm, room(Status.PROCESSING)) }
        assertText("Убираю голоса")
        assertText("40%")
    }

    @Test
    fun markupForHost() {
        val vm = vm()
        show { RoomScreen(vm, room(Status.MARKUP)) }
        assertText("Начать запись")
        assertText("Раздать по кругу")
    }

    @Test
    fun markupForGuest() {
        val vm = vm()
        show { RoomScreen(vm, room(Status.MARKUP, me = "p2")) }
        assertText("Хост раздаёт реплики")
        assertText("Привет, друг!")
        assertText("Вася (ты)")
        assertText("Никто — останется оригинал")
    }

    @Test
    fun recording() {
        val vm = vm()
        show { RoomScreen(vm, room(Status.RECORDING)) }
        assertText("Привет, друг!")
        assertText("✓ записано")
        assertText("Перезаписать")
        assertText("Кто как")
        assertText("готов ✓")
        assertText("Собрать сейчас")
    }

    @Test
    fun recordingWithoutLines() {
        val vm = vm()
        show { RoomScreen(vm, room(Status.RECORDING, me = "p3")) }
        assertText("жди премьеру")
    }

    @Test
    fun rendering() {
        val vm = vm()
        show { RoomScreen(vm, room(Status.RENDERING)) }
        assertText("Собираем вашу озвучку")
    }

    @Test
    fun result() {
        val vm = vm()
        show { RoomScreen(vm, room(Status.DONE)) }
        assertText("Премьера для всех")
        assertText("Озвучено реплик: 1")
        assertText("Ещё раунд с этим видео")
    }

    @Test
    fun lineEditorAdjustsAndClampsTime() {
        show {
            var start by remember { mutableLongStateOf(1000L) }
            var end by remember { mutableLongStateOf(2500L) }
            LineEditorFields(
                text = "Привет, друг!",
                onText = {},
                start = start,
                end = end,
                durationMs = 10_000,
                currentPosition = { 9_900L },
                onStart = { start = it },
                onEnd = { end = it },
                onDelete = {},
            )
        }
        assertText("Начало: 0:01.0")
        compose.onAllNodesWithText("+0.5").onFirst().performClick()
        compose.waitForIdle()
        assertText("Начало: 0:01.5")
        // Начало нельзя сдвинуть ближе 0.3 с к концу (2.5 − 0.3 = 2.2)
        compose.onAllNodesWithText("+0.5").onFirst().performClick()
        compose.onAllNodesWithText("+0.5").onFirst().performClick()
        compose.waitForIdle()
        assertText("Начало: 0:02.2")
        // Конец «= текущий момент» упирается в длину видео
        compose.onAllNodesWithText("= текущий момент", substring = true)[1].performClick()
        compose.waitForIdle()
        assertText("Конец: 0:09.9")
    }

    @Test
    fun settingsDialog() {
        val vm = vm()
        show { SettingsDialog(vm) {} }
        assertText("Сдвиг голоса")
    }
}
