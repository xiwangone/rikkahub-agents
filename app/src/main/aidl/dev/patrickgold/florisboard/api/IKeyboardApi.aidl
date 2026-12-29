// IKeyboardApi.aidl — the agent-keyboard remote API surface.
//
// All methods (except connect()) require the session token returned by
// connect(). The token is invalidated when the binding is dropped or the
// IME service is destroyed.
//
// All boolean-returning methods return true on success and false when the
// operation cannot be performed (no active InputConnection, rate-limited,
// password field, etc.). String-returning methods return null in those cases.
//
// Declaration order IS the binder transaction code order: this file must
// stay method-for-method identical to the keyboard-side AIDL. Methods are
// only ever appended at the end, never inserted, removed, or reordered —
// a shifted code silently lands on a different method on the other side.
package dev.patrickgold.florisboard.api;

import dev.patrickgold.florisboard.api.EditorInfoBundle;

interface IKeyboardApi {

    // Handshake — returns a session token for this bind. Returns null if the
    // caller is not authorised (signature permission missing).
    String connect();

    // Returns the protocol version implemented by this keyboard.
    int getApiVersion();

    // Core text actions
    boolean typeText(String token, String text);
    boolean pressKey(String token, int keyCode);
    boolean deleteChars(String token, int count);
    boolean clearField(String token);

    // Read
    String getCurrentText(String token);
    String getSelectedText(String token);
    EditorInfoBundle getEditorInfo(String token);

    // Cursor
    boolean setCursorPosition(String token, int pos);
    boolean selectRange(String token, int start, int end);

    // Diagnostics (appended; safe to call without a token so a rejected
    // caller can still learn why). getLastError returns
    // "CODE|retryable=0|detail|at=<epoch-ms>" or null if no error has
    // been recorded. Codes: WHITELIST_REJECTED, INVALID_TOKEN,
    // SENSITIVE_FIELD, RATE_LIMITED, NO_EDITOR, INVALID_ARGUMENT,
    // OPERATION_FAILED, SETTINGS_INVALID,
    // SETTINGS_VERSION_UNSUPPORTED. getApiInfo returns
    // "apiVersion=<n>|package=<pkg>|action=<bind action>".
    String getLastError();
    String getApiInfo();

    // Companion settings / theme (API v2; appended at the end so the
    // transaction codes of the methods above stay unchanged).
    // exportSettings returns the keyboard settings as a JSON string, or
    // null when they cannot be read. importSettings applies a settings
    // JSON previously produced by exportSettings.
    String exportSettings(String token);
    boolean importSettings(String token, String json);

    // Theme follow: 0 = system, 1 = light, 2 = dark.
    boolean setThemeMode(String token, int mode);
}
