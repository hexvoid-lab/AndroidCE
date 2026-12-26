package com.smith.ce

/**
 * ВАЖНО: нативная библиотека грузится только внутри root-процесса (см. RootServer).
 * В обычном процессе приложения (untrusted_app) вызывать exec() нельзя и не нужно -
 * UI общается с root-демоном через RootShell.
 */
object NativeBridge {
    external fun exec(cmd: String): String
}
