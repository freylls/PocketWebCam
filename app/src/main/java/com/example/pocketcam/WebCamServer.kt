package com.example.pocketcam

import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.InputStream

class WebCamServer(
    port: Int,
    private val onTorchChange: (Int) -> Unit,
    private val onTransformChange: (String) -> Unit,
    private val onSwitchCamera: () -> Unit
) : NanoHTTPD(port) {

    @Volatile
    var latestFrame: ByteArray = ByteArray(0)

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val params = session.parms

        return when {
            uri == "/stream" -> {
                val mjpegStream = MjpegInputStream()
                newChunkedResponse(
                    Response.Status.OK,
                    "multipart/x-mixed-replace; boundary=frame",
                    mjpegStream
                )
            }
            uri == "/control" -> {
                params["torch"]?.toIntOrNull()?.let { onTorchChange(it.coerceIn(0, 100)) }
                params["action"]?.let { action ->
                    if (action == "switch") onSwitchCamera()
                    else onTransformChange(action)
                }
                newFixedLengthResponse(Response.Status.OK, "text/plain", "OK")
            }
            else -> newFixedLengthResponse(Response.Status.OK, "text/html", getHtmlPage())
        }
    }

    private inner class MjpegInputStream : InputStream() {
        private var currentStream: ByteArrayInputStream? = null

        override fun read(): Int {
            if (currentStream == null || currentStream?.available() == 0) {
                val frame = latestFrame
                if (frame.isEmpty()) {
                    Thread.sleep(15)
                    return read()
                }
                val header = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n".toByteArray()
                val footer = "\r\n".toByteArray()
                currentStream = ByteArrayInputStream(header + frame + footer)
            }
            return currentStream!!.read()
        }
    }

    private fun getHtmlPage(): String = """
        <!DOCTYPE html>
        <html>
        <head>
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>PocketCam Live</title>
            <style>
                body { background: #111; color: #fff; font-family: sans-serif; text-align: center; margin: 0; padding: 16px; }
                img { max-width: 100%; max-height: 70vh; border: 2px solid #333; border-radius: 8px; background: #000; }
                .controls { max-width: 500px; margin: 16px auto; background: #1e1e1e; padding: 16px; border-radius: 12px; }
                button { background: #2979ff; color: white; border: none; padding: 10px 16px; margin: 6px; border-radius: 6px; font-size: 14px; cursor: pointer; }
                button:hover { background: #1565c0; }
                input[type=range] { width: 80%; margin: 12px 0; }
            </style>
        </head>
        <body>
            <h2>PocketCam Live Feed</h2>
            <img src="/stream" alt="Camera Stream" />
            <div class="controls">
                <div>
                    <label>Flashlight Level: <span id="tVal">0</span>%</label><br>
                    <input type="range" min="0" max="100" value="0" oninput="setTorch(this.value)">
                </div>
                <div>
                    <button onclick="sendAction('rotate')">Rotate 90°</button>
                    <button onclick="sendAction('mirror')">Mirror</button>
                    <button onclick="sendAction('flip')">Flip</button>
                    <button onclick="sendAction('switch')">Switch Camera</button>
                </div>
            </div>
            <script>
                function setTorch(val) {
                    document.getElementById('tVal').innerText = val;
                    fetch('/control?torch=' + val);
                }
                function sendAction(act) {
                    fetch('/control?action=' + act);
                }
            </script>
        </body>
        </html>
    """.trimIndent()
}
