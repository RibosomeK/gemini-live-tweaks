# Gemini Live Tweaks

An LSPosed module for the Google app (`com.google.android.googlequicksearchbox`). This fork adds in-chat Live routing, voice exit, Chinese display conversion, a multilingual settings screen, and compatibility work for Google app 17.84.16. It is not affiliated with Google.

## English

### Features
- **Live on the lock screen:** optionally bypass the Google app's unlock prompt for Live. This does not unlock Android. A person whose voice can trigger the assistant may be able to start Live without unlocking; review Voice Match and disable this option if inappropriate.
- **Hey Google → Live:** on the home screen and within Gemini, route a hotword into Live. In an existing chat, the module tries to preserve the current chat ID instead of opening a new conversation.
- **Voice exit:** commands such as “exit Gemini” first request that Live stop, then close the Gemini task after the controller reports it has stopped. “End session” and the X button end Live while leaving Gemini open. Exit commands are matched against a fixed set of expressions in Chinese, English, Japanese, Korean, Spanish, French, German, Portuguese, Italian and Russian; recognition depends on transcription and wording. Other languages and all phrasings are not guaranteed.
- **Chinese display conversion:** choose Off, Traditional Chinese or Simplified Chinese regardless of the configured Gemini language. It converts supported rendered text locally; it does not change the cloud model's response, stored content, or Live audio. Some custom views or styled strings may not be converted.
- **Settings:** manually select one of ten interface languages or follow the system; light/dark appearance follows the system. The status card reports a recent Google-process hook heartbeat, not proof that every feature works. The launcher icon may be hidden; open the module's settings entry in LSPosed.
- **Audio focus:** handling attempts to keep Live active for certain focus-loss reasons caused by another audio client or ducking. It does not cover every interruption and does not guarantee simultaneous playback. Calls and other explicitly different reasons are not intentionally intercepted.

### Problems, investigation and approach
1. Originally, hotword handling outside Gemini used a different activity path from hotwords in an open chat. An early approach opened a new conversation; tapping the in-page Live button competed with Google's speech-to-text microphone, and swallowing the original intent disrupted subsequent hotwords. The current approach rewrites the in-app hotword route before delivery while keeping the invocation extras and supplying the observed chat ID. If identification fails, a new-chat route remains possible.
2. The original auto-exit logic relied on a Live service lifecycle that did not reliably reflect the newer in-process controller. Controller log markers were added for session state. Later, closing the activity on an explicit exit command sometimes left Live running; the current code requests the controller's stop operation and waits for the stopped marker before closing the task. X and ordinary end-session commands are not treated as exit-app commands.
3. Repeated hotwords were sometimes suppressed until a timeout. Inspection of Google app 17.84.16 showed a suppression service whose applicable timeout was 60 seconds; the fork caps applicable non-Live suppression requests at one second, while leaving the Live-active reason unchanged. A three-second cap was observed to allow repeated launches; the current features have been confirmed by the user. Shorter suppression can allow overlapping audio flows.
4. Logs showed regular voice input requesting audio focus just after an in-place Live launch, causing Live to lose focus. The module now attempts to skip that competing open-mic request during a short window after its own rewrite. A confirmed early controller stop also clears the module's Live state even when the session lasted less than one second. These hooks are specific to the tested Google app version.
5. The installed Google app obfuscates Compose text classes, so an earlier generic text hook missed reply text. The display hook now targets the observed rendered-text node and the chat input hint separately, preserving ranges when possible. This is display conversion, not a model instruction; existing text may need to be redrawn after changing the setting.

### Validation and limitations
The user confirmed that the current features work. Hooks use version-specific obfuscated internals and may stop working after Google app updates. The settings switches and the lock-screen shortcut require LSPosed and the Google app scope.

## 繁體中文

### 功能
- **鎖屏進入 Live：**可選擇略過 Google App 的解鎖提示，直接進入 Live；這不會解除 Android 鎖定。能觸發助理的人可能在未解鎖時啟動 Live，請檢查 Voice Match，並按需要關閉此功能。
- **Hey Google 進入 Live：**在桌面或 Gemini 內啟動 Live；在既有聊天中會嘗試保留目前的聊天 ID，避免另開對話。
- **語音退出：**說「退出 Gemini」會先要求停止 Live，待控制器回報停止後再關閉 Gemini 工作階段；「結束對話」和 X 只結束 Live、留在 Gemini。退出指令使用中、英、日、韓、西、法、德、葡、義、俄文的固定語句，實際效果取決於轉寫與措辭，並非保證涵蓋所有語言或說法。
- **中文顯示轉換：**可選不轉換、繁體或簡體，與 Gemini 的主要語言設定無關。轉換在本機作用於支援的畫面文字，不修改雲端模型回覆、儲存內容或 Live 語音；部分自訂檢視或帶格式文字可能未轉換。
- **設定介面：**可選十種介面語言或跟隨系統；深淺色跟隨系統。狀態卡片顯示最近是否在 Google 程序收到模組訊號，不代表每個功能都正常。桌面圖示可隱藏，仍可從 LSPosed 模組設定入口開啟。
- **音訊焦點：**處理會嘗試在特定其他音訊來源取得焦點或要求降低音量時保留 Live，不能保證涵蓋所有中斷或同時播放；程式沒有刻意攔截被明確分類為電話等其他原因的事件。

### 問題、探索與處理
1. Gemini 已開啟時的熱詞路徑與桌面不同。曾嘗試直接開啟 Live，但會另開聊天；自動點頁內按鈕曾與語音轉文字搶麥克風，而吞掉原始請求則破壞後續熱詞。現在於請求送達前改寫應用內路由，保留喚醒資料並帶入觀察到的聊天 ID；若無法取得 ID，仍可能進入新聊天。
2. 原始退出邏輯依賴舊版 Live 服務生命週期，無法可靠反映新版程序內控制器。後來加入控制器日誌標記偵測狀態；但辨識到明確退出指令後直接關閉畫面，有時會留下背景 Live。目前先請控制器停止，確認停止後再關閉工作階段；X 和普通結束對話指令不會觸發退出。
3. 熱詞有時被抑制直到逾時。檢查 Google App 17.84.16 後，發現適用的抑制服務預設逾時為 60 秒；本 fork 將適用的非 Live 抑制上限改為一秒，保留 Live 進行中原因的原設定。三秒版本曾觀察到可連續喚醒；使用者已確認目前功能正常運行。時間太短可能造成音訊流程重疊。
4. 日誌顯示 Live 在應用內啟動後，一般語音輸入又取得音訊焦點，導致 Live 失去焦點。模組現在嘗試在自身改寫後的短時間內略過該競爭性開麥克風請求；即使 Live 不到一秒就結束，確認控制器停止後也會清除狀態。這些處理依賴特定版本。
5. 手機上的 Google App 將 Compose 文字類別混淆，早期通用攔截因此漏掉回覆文字。目前改為處理觀察到的顯示節點和聊天框提示，並盡可能保留文字範圍格式。這是顯示轉換，不是模型指令；切換設定後既有文字可能需要重新繪製。

### 驗證與限制
使用者已確認目前各項功能正常運行。模組依賴混淆的 Google 內部類別，Google App 更新後可能失效；需要 LSPosed 並勾選 Google 作用域。

## Español

### Funciones
- **Live en la pantalla de bloqueo:** permite omitir la solicitud de desbloqueo de Google para entrar en Live; no desbloquea Android. Una persona cuya voz active el asistente podría iniciar Live sin desbloquear. Revisa Voice Match y desactiva la opción si no la necesitas.
- **Hey Google → Live:** inicia Live desde el inicio o desde Gemini. En un chat existente intenta conservar su identificador en vez de abrir una conversación nueva.
- **Salida por voz:** órdenes como «exit Gemini» solicitan detener Live y cierran la tarea de Gemini cuando el controlador confirma la parada. «End session» y la X solo terminan Live y mantienen Gemini abierto. La detección usa frases concretas en chino, inglés, japonés, coreano, español, francés, alemán, portugués, italiano y ruso; depende de la transcripción y no cubre todas las expresiones ni todos los idiomas.
- **Conversión visual del chino:** elige desactivada, tradicional o simplificado, independientemente del idioma de Gemini. Convierte texto mostrado compatible en el dispositivo; no cambia la respuesta original del servidor, el contenido guardado ni el audio de Live. Algunas vistas o textos con formato pueden no convertirse.
- **Ajustes:** selección manual de diez idiomas o idioma del sistema; el tema claro/oscuro sigue al sistema. La tarjeta de estado indica una señal reciente del módulo en el proceso de Google, no que todas las funciones funcionen. El icono puede ocultarse y los ajustes siguen disponibles en LSPosed.
- **Foco de audio:** una función intenta mantener Live activo ante determinados motivos de pérdida de foco por otro cliente o por atenuación. No cubre todas las interrupciones ni garantiza reproducción simultánea. No intercepta intencionalmente llamadas u otros motivos clasificados de forma distinta.

### Problemas, investigación y solución
1. La ruta de activación en un chat abierto era distinta a la de la pantalla de inicio. Abrir Live directamente creó conversaciones nuevas; pulsar el botón de Live compitió con el micrófono de dictado y descartar el intent original perjudicó activaciones posteriores. Ahora se reescribe la ruta antes de entregarla, conservando los datos de invocación y usando el ID de chat observado. Si no se obtiene, aún podría abrirse un chat nuevo.
2. La salida original dependía del ciclo de vida de un servicio antiguo y no reflejaba bien el controlador actual. Se añadieron marcadores de registro para detectar su estado. Cerrar solo la pantalla tras una orden explícita podía dejar Live activo; ahora se solicita la parada del controlador y se espera su confirmación antes de cerrar la tarea. La X y las órdenes ordinarias de terminar la conversación no cierran Gemini.
3. Algunas activaciones quedaron suprimidas hasta agotar el tiempo. En Google app 17.84.16 se identificó un servicio con un límite aplicable de 60 segundos; el fork limita a un segundo las solicitudes de supresión no correspondientes a Live activo. Con tres segundos se observaron activaciones repetidas; el usuario confirmó que las funciones actuales funcionan correctamente. Un límite menor puede solapar procesos de audio.
4. Los registros mostraron que el dictado solicitaba el foco de audio después del inicio de Live y provocaba su pérdida. Ahora se intenta omitir esa apertura de micrófono durante una breve ventana tras la redirección del módulo; una parada confirmada también limpia el estado aunque Live haya durado menos de un segundo. Estas medidas dependen de la versión.
5. Google ofuscó las clases de texto de Compose y el primer hook genérico no alcanzaba el texto de respuesta. El código actual trata el nodo de visualización identificado y el texto de sugerencia del campo de chat, conservando los rangos cuando es posible. Es una conversión visual, no una instrucción al modelo; el texto existente puede necesitar volver a dibujarse tras cambiar la opción.

### Verificación y límites
El usuario confirmó que las funciones actuales funcionan correctamente. Los hooks dependen de clases internas ofuscadas y pueden dejar de funcionar al actualizar Google app. Se necesita LSPosed con Google en el ámbito.

## Install / 安裝 / Instalación

1. Install the APK from the release. / 安裝 release 中的 APK。 / Instala el APK de la versión publicada.
2. Enable the module in LSPosed and select Google as its scope. / 在 LSPosed 啟用模組並勾選 Google。 / Activa el módulo en LSPosed y selecciona Google como ámbito.
3. Restart the Google app or device. / 重新啟動 Google App 或手機。 / Reinicia la aplicación de Google o el dispositivo.

## Build / 建置 / Compilación

JDK 17+, Android SDK platform 36, Android build-tools, Python 3 and the included Xposed API jar are required. On Windows set `JAVA_HOME` and `ANDROID_HOME`, then run `./build.ps1`; on a Unix-like system run `./build.sh`. The output is `build/GeminiLiveTweaks.apk`. The bundled debug key is for consistent development updates, not production release security.

License: WTFPL v2; the included Xposed API jar retains its own Apache-2.0 license.
