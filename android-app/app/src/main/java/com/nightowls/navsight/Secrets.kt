package com.nightowls.navsight

/**
 * OPTIONAL online helper for handwriting (works best for Bangla handwriting).
 * Leave the key empty ("") and the app works fully offline, as before.
 * Get a free key at https://aistudio.google.com/apikey and paste it between the quotes.
 * Do NOT upload this file to GitHub with your key inside.
 */
object Secrets {
    const val GEMINI_API_KEY = ""
    // Model names change over time. If you see "model not found" in Logcat, check https://ai.google.dev/gemini-api/docs/models
    const val GEMINI_MODEL = "gemini-3.5-flash"
}
