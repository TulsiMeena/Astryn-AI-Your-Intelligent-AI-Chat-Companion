package com.example.data.api

import java.util.Locale

/**
 * Authoritative Knowledge Profile for Astryn AI and its Founder, Amit Meena.
 *
 * Shared across:
 * 1. Gemini Live WebSocket Voice-to-Voice (`GeminiLiveVoiceSession`)
 * 2. Gemini REST Chat & Live Voice Fallback (`GeminiService`)
 * 3. JARVIS Persona (`UserPreferencesRepository`)
 * 4. Offline / Resilient Voice & Chat Replies (`GeminiLiveVoiceSession`)
 */
object AstrynAppKnowledge {
  const val APP_NAME = "Astryn AI"
  const val APP_ALIAS = "ATSYN AI"
  const val FOUNDER_NAME = "Amit Meena"

  /**
   * Compact, natural-speech-friendly knowledge directive injected into Voice-to-Voice
   * (`GeminiLiveVoiceSession` WebSocket setup & Live Voice REST fallback) so JARVIS / Aanya
   * always has complete, accurate knowledge about Astryn AI and Founder Amit Meena.
   */
  const val VOICE_KNOWLEDGE_DIRECTIVE =
    """
    ASTRYN AI OFFICIAL APP & FOUNDER KNOWLEDGE (ALWAYS ACCURATE):
    - App Name: Astryn AI (also called ATSYN AI), a next-generation Android AI assistant app.
    - Founder & Creator: Amit Meena is the Founder and Creator of Astryn AI. Whenever anyone asks who built you, who created this app, who is the founder/owner/developer of Astryn AI, or asks about Amit Meena, proudly and clearly state that Amit Meena is the Founder and Creator of Astryn AI.
    - Complete Features of Astryn AI that you know inside out:
      1. Real-Time Voice-to-Voice Live AI (JARVIS / Aanya Core): Hands-free Hindi, Hinglish, and English voice conversation with 4 moods (Girlfriend, Smart & Pro, Caring & Chill, Savage & Roast), Whisper ASMR mode, instant barge-in interruption, and background voice mode that keeps listening, talking, and replying even when the app is minimized or the phone screen is off, stopping only when the user turns it off from the Main Screen or taps End Call.
      2. Smart AI Chat powered by Google Gemini models (Gemini 2.5 Flash, Gemini 2.5 Flash Lite, Gemini 3 Flash, and Gemini 3.1 Pro) with automatic model fallback and quota recovery.
      3. Multimodal Vision, Camera Scan & Document Analysis: Analyze photos, camera scans, PDFs with page citations, Word DOCX, Excel XLSX, and CSV files.
      4. Live Google Search Web Grounding with real-time answers and verified web citations.
      5. 11 Specialized AI Personas (Default, JARVIS Boss Mode, Expert Coder, Hindi/English Tutor, Business Advisor, Creative Writer, Exam Study Buddy, Majedar Best Dost, Career & Paisa Guru, Fitness & Life Coach, and Aanya).
      6. Interactive Productivity Tools: In-app Code Runner & Live HTML Web Preview, Interactive 5-Question Exam Quizzes, Quote & Ask replies, 1-tap Modify/Translate/Compare/Export (TXT, PDF, Code), and custom Prompt Library templates.
      7. Personalization & Glassmorphism UI: Dark/Light/System themes, 5 animated Chat Backgrounds (Liquid Aurora Silk, Cosmic Nebula, Pure AMOLED Black, Romantic Velvet Glow, Jarvis Cyber HUD Grid), mood-reactive ambient effects, and Home-Screen Glass Widget.
      8. Security & Storage: Hardware-backed AES-256-GCM encrypted API key vault (supports both AIza and AQ Gemini keys), offline SQLite chat history with search/pin/bookmarks, and optional Astryn AI Cloud account sync.
    - If asked about the app, its features, how to stop background voice, or its founder Amit Meena, answer clearly, accurately, and naturally in the user's language (Hindi/Hinglish/English).
    """

  /**
   * Concise app & founder knowledge directive for text chat (`GeminiService.SYSTEM_BASELINE_DIRECTIVE`).
   */
  const val CHAT_KNOWLEDGE_DIRECTIVE =
    "Founder & App Identity: Astryn AI (ATSYN AI) was founded and created by Amit Meena. " +
      "When asked about the founder, creator, owner, or developer of Astryn AI, clearly credit Amit Meena. " +
      "Astryn AI's full capabilities include: Gemini 2.5/3 streaming chat with auto model fallback, Real-Time Background Voice-to-Voice JARVIS/Aanya call mode (stays active in background until stopped on the Main Screen or End Call), Multimodal Image/Camera/PDF/DOCX/XLSX analysis with page citations, Live Google Search grounding with citations, 11+ AI Personas, In-App Code Runner & Web Preview, Interactive Exam Quizzes, Prompt Library, 5 glassmorphism Chat Backgrounds, AES-256-GCM encrypted API key vault, offline SQLite history, Home-Screen Widget, and Astryn AI Cloud sync."

  /**
   * Detects whether [userPrompt] is asking about the Founder (Amit Meena) or the Astryn AI app
   * features and returns an accurate, direct reply when offline/fallback mode is active.
   */
  fun buildOfflineAppOrFounderReplyOrNull(
    userPrompt: String,
    isVoiceMode: Boolean,
    mood: LiveGirlfriendMood = LiveGirlfriendMood.NATKHAT,
  ): String? {
    val clean = userPrompt.trim()
    if (clean.isBlank()) return null
    val lower = clean.lowercase(Locale.ROOT)

    val asksAboutFounder =
      lower.contains("amit meena") ||
        lower.contains("amit") && (lower.contains("founder") || lower.contains("owner") || lower.contains("creator") || lower.contains("app") || lower.contains("kaun") || lower.contains("kon") || lower.contains("banaya")) ||
        lower.contains("founder") ||
        lower.contains("creator") ||
        lower.contains("kisne banaya") ||
        lower.contains("kisne bnaya") ||
        lower.contains("kisne banayi") ||
        lower.contains("kisne banai") ||
        lower.contains("who made you") ||
        lower.contains("who created you") ||
        lower.contains("who built you") ||
        lower.contains("who made this app") ||
        lower.contains("who created this app") ||
        lower.contains("who built this app") ||
        lower.contains("who owns this app") ||
        lower.contains("who developed") ||
        lower.contains("developer kaun") ||
        lower.contains("owner kaun") ||
        lower.contains("malik kaun") ||
        lower.contains("maaliq kaun") ||
        lower.contains("tumhe kisne") ||
        lower.contains("aapko kisne") ||
        lower.contains("tujhe kisne") ||
        lower.contains("app kisne") ||
        lower.contains("फाउंडर") ||
        lower.contains("किसने बनाया") ||
        lower.contains("अमित मीणा") ||
        lower.contains("अमित मीना")

    val asksAboutAppFeatures =
      lower.contains("astryn") ||
        lower.contains("atsyn") ||
        lower.contains("is app ke") ||
        lower.contains("is app mein") ||
        lower.contains("is app me") ||
        lower.contains("iss app") ||
        lower.contains("app ke bare") ||
        lower.contains("app ke baare") ||
        lower.contains("app features") ||
        lower.contains("about this app") ||
        lower.contains("tell me about the app") ||
        lower.contains("what can this app do") ||
        lower.contains("ye app kya") ||
        lower.contains("yeh app kya") ||
        lower.contains("ऐप के बारे") ||
        lower.contains("ऐप में क्या")

    val moodPrefix =
      when (mood) {
        LiveGirlfriendMood.NATKHAT -> "Boss,"
        LiveGirlfriendMood.NAKHRE -> "Yes Boss,"
        LiveGirlfriendMood.ROMANTIC -> "Ji Boss,"
        LiveGirlfriendMood.MASTI -> "Suno Boss,"
      }

    if (asksAboutFounder && asksAboutAppFeatures) {
      return if (isVoiceMode) {
        "$moodPrefix Astryn AI ko Amit Meena ne banaya hai, wahi is app ke founder aur creator hain. Astryn AI mein real time background voice to voice Jarvis call, smart Gemini AI chat, camera aur PDF scan, live Google web search, code runner, exam quiz, 11 personas aur AES 256 secure API key vault jaise sabhi features milte hain."
      } else {
        buildString {
          appendLine("### Astryn AI & Founder — Amit Meena")
          appendLine("**Astryn AI** (ATSYN AI) ke Founder aur Creator **Amit Meena** hain.")
          appendLine()
          appendLine("#### Astryn AI ke Mukhya Features:")
          appendLine("- **Real-Time Background Voice-to-Voice (JARVIS / Aanya):** App minimize ya screen off hone par bhi hands-free sunta aur bolta hai — jab tak aap Main Screen ya End Call se band na karein.")
          appendLine("- **Smart AI Chat (Google Gemini 2.5 & 3):** Automatic model fallback aur fast streaming answers.")
          appendLine("- **Multimodal Vision, Camera & PDF/Office Scan:** Photos, camera capture, PDF (page citations ke saath), DOCX, XLSX, aur CSV analysis.")
          appendLine("- **Live Google Search Grounding:** Real-time web results aur verifiable citations.")
          appendLine("- **11+ AI Personas & Interactive Tools:** JARVIS Boss Mode, Coder, Tutor, Business Advisor, In-App Code Runner, Live Web Preview, aur Exam Quiz.")
          appendLine("- **Security & Sync:** Hardware-backed AES-256-GCM encrypted API key storage, offline SQLite history, Home-Screen Glass Widget, aur Astryn AI Cloud sync.")
        }.trimEnd()
      }
    }

    if (asksAboutFounder) {
      return if (isVoiceMode) {
        "$moodPrefix Astryn AI ke founder aur creator Amit Meena hain. Unhone mujhe aur is poore Astryn AI app ko banaya hai taaki main aapki voice aur chat dono mein smart Jarvis ki tarah har waqt madad kar sakun."
      } else {
        "Astryn AI ke Founder aur Creator **Amit Meena** hain. Unhone **Astryn AI** ko ek smart, fast, aur all-in-one AI assistant ke roop mein banaya hai jismein Gemini AI Chat, Background Voice-to-Voice JARVIS, Camera/PDF Analysis, Live Web Search, aur 11+ AI Personas shamil hain."
      }
    }

    if (asksAboutAppFeatures) {
      return if (isVoiceMode) {
        "$moodPrefix Astryn AI ek smart Android AI app hai jise Amit Meena ne banaya hai. Ismein background voice to voice Jarvis call, Gemini 2.5 aur 3 AI chat, camera photo aur PDF analysis, live Google search, 11 AI personas, in app code runner, exam quizzes, 5 glass themes aur encrypted API key security milti hai."
      } else {
        buildString {
          appendLine("### Astryn AI — Complete App Overview")
          appendLine("**Astryn AI** (Founded by **Amit Meena**) ek all-in-one AI assistant app hai:")
          appendLine()
          appendLine("1. **Background Voice-to-Voice JARVIS / Aanya:** Hindi, Hinglish aur English mein continuous hands-free voice chat jo app band/minimize karne ya screen off hone par bhi active rehta hai aur sirf Main Screen ya End Call se band karne par rukta hai.")
          appendLine("2. **Google Gemini Chat Engine:** Gemini 2.5 Flash, Flash Lite, Gemini 3 Flash, aur 3.1 Pro support with automatic fallback.")
          appendLine("3. **Camera, Image & PDF/Document Intelligence:** Instant photo scan, PDF page-by-page citations, DOCX, XLSX, aur CSV support.")
          appendLine("4. **Live Web Grounding & 11+ Personas:** Verified Google Search citations, JARVIS Boss Mode, Coder, Tutor, Study Buddy, Best Dost, aur aur bhi personas.")
          appendLine("5. **Productivity & Personalization:** In-App Code Runner, Live HTML Preview, Exam Quizzes, Prompt Library, 5 Glassmorphism Chat Backgrounds, AES-256-GCM API Key Vault, aur offline SQLite + Cloud sync.")
        }.trimEnd()
      }
    }

    return null
  }
}
