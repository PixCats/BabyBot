package baby.bot.app.model

enum class BabyBotState {
    IDLE,           // default, blinking, looking around
    LISTENING,      // user is speaking, STT active
    THINKING,       // LLM processing
    SEARCHING,      // web search in progress
    RESPONDING,     // TTS speaking
    TYPING,         // user typed, waiting for response
    EXECUTING,      // running a command (open app, navigate, etc.)
    ERROR           // something went wrong
}
