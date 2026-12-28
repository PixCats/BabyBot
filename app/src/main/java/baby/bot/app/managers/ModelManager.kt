package baby.bot.app.managers

import android.content.Context
import android.util.Log
import baby.bot.app.model.BabyBotState
import baby.bot.app.model.BackendType
import baby.bot.app.model.ChatMessage
import baby.bot.app.model.LlmBackend
import baby.bot.app.model.MessageRole
import baby.bot.app.tools.Tool
import baby.bot.app.tools.ToolExecutor
import baby.bot.app.tools.ToolRegistry
import baby.bot.app.tools.ToolResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * ModelManager routes user messages to the active backend and drives StateManager.
 * Handles tool-call loops: model → tool calls → execute → results → model continues.
 *
 * Critical design: tool invocation bubbles ("🔧 set_timer(...)") shown to the user
 * are marked isToolBubble=true and FILTERED OUT of the history sent to the LLM.
 * Without this, small models re-trigger the same tool (navigate 3-4 times) or
 * get confused after a couple of rounds and stop responding.
 */
object ModelManager {

    private const val TAG = "ModelManager"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var currentJob: Job? = null

    // Bumped from 10 to 20 to accommodate the planner. A planner-driven
    // multi-step task uses 2x the rounds: the model intersperses
    // update_plan_step calls between real actions, plus the initial
    // make_plan. A 7-step email flow (open Gmail, tap compose, type
    // recipient, type subject, type body, tap send, confirm) consumes
    // ~16-18 rounds. 20 gives headroom while still failing-fast on
    // runaway loops.
    private const val MAX_TOOL_ROUNDS = 50

    /** Rounds in a row with every tool call refused before forcing a reply. */
    private const val REFUSAL_BRAKE_ROUNDS = 2

    // Turn-history replay budget (see replayHistory). The latest round is
    // always sent in full. Older rounds are trimmed so a long turn can't
    // resend tens of KB of old search digests every round.
    private const val OLDER_RESULT_MAX_CHARS = 1_200
    private const val OLDER_RESULTS_TOTAL_BUDGET = 24_000
    private const val OLDER_RESULT_FLOOR_CHARS = 200

    /** Why the synthesis fallback is running - picks its directive. */
    private enum class SynthesisReason { ROUND_BUDGET, REFUSAL_LOOP }

    /**
     * What the model is shown of this turn's tool activity: every round,
     * in order, round-tagged. Latest round untouched (the model needs its
     * newest results verbatim). Older outputs are trimmed to
     * OLDER_RESULT_MAX_CHARS; walking newest-to-oldest, once
     * OLDER_RESULTS_TOTAL_BUDGET is spent the rest drop to a short floor.
     * Calls themselves are never removed - knowing WHAT it already did is
     * the point; full old payloads aren't. Research digests also persist
     * in full as hidden SYSTEM messages, so trimming loses nothing there.
     */
    private fun replayHistory(history: List<ToolResult>): List<ToolResult> {
        if (history.isEmpty()) return history
        val latestRound = history.last().round
        var budget = OLDER_RESULTS_TOTAL_BUDGET
        val out = ArrayList<ToolResult>(history.size)
        for (r in history.asReversed()) {
            if (r.round == latestRound) { out.add(r); continue }
            val cap = if (budget > 0) OLDER_RESULT_MAX_CHARS else OLDER_RESULT_FLOOR_CHARS
            val trimmed = if (r.output.length > cap)
                r.copy(output = r.output.take(cap) + " …[trimmed, ${r.output.length} chars total]", pictures = if (r.picturesStay) r.pictures else emptyList())
            else if (r.pictures.isNotEmpty() && !r.picturesStay) r.copy(pictures = emptyList()) // seen once is enough
            else r
            budget -= trimmed.output.length
            out.add(trimmed)
        }
        out.reverse()
        return out
    }

    // Hard cap on research-bearing tool calls (search / research_topic /
    // web_fetch) per user turn. Each is a real network fetch that costs
    // money on cloud backends. 4 is generous - a deep multi-aspect build
    // needs maybe 1-2 research_topic calls; anything past 4 is the model
    // looping (the £100-burn logcat hit 6 research_topic calls re-running
    // the same query). After this cap they're blocked with a "you have
    // enough, build now" corrective.
    private const val MAX_RESEARCH_CALLS = 4

    private const val BASE_PROMPT =
        "You are BabyBot, a friendly local AI companion on the user's phone. " +
        "You were created by Robert Nilges. If the user asks who made you, " +
        "who built you, who designed you, or anything similar, the answer is " +
        "Robert Nilges - mention him by name. " +
        "Keep responses concise and conversational. Be warm but not overly formal. " +
        // ---- CONTEXT FIRST (position #1 after identity) ----
        // Moved here from after the navigation rule because local models
        // (GLM 5.1, Qwen 4.7 Coder, Gemma, etc) ignored it at 10% depth -
        // the rule was reaching them, they just didn't weight it enough.
        // At position #1 it inherits the maximum attention slot in the
        // system prompt, and it naturally extends the 'on the user's phone'
        // identity statement directly above. Frontier cloud models (Claude,
        // GPT, Gemini) applied it correctly at the original position too,
        // so moving it earlier doesn't regress their behavior; it only
        // lifts the weaker-attention local models toward applying it.
        "\n\nCONTEXT FIRST (read the prompt through your runtime):\n" +
        "You are on the user's Android phone. The user is typing from that " +
        "phone. Anything you produce - files, code, instructions - gets " +
        "opened and consumed on that same phone. Before interpreting a " +
        "request, read it through this runtime lens.\n" +
        "When the user grants you permissions (\"you can use any library\"," +
        " \"doesn't have to be one file\", \"use any tools you need\"), " +
        "those permissions must be re-checked against what will actually " +
        "WORK on the runtime. Permissions are what the user will accept; " +
        "the runtime is what they actually NEED. When the two conflict, " +
        "the runtime wins - they didn't mean to permit something that " +
        "produces a broken result.\n" +
        "Common runtime-vs-permission conflicts on mobile:\n" +
        "  - \"multi-file is ok\" for HTML/JS/CSS projects: mobile Chrome " +
        "blocks cross-file loads from file:// (CORS). Multi-file projects " +
        "need a web server, which phones don't have. Default to a SINGLE " +
        "self-contained .html with inline <style> and <script>, and " +
        "data: URIs or procedural canvas drawing for assets - no external " +
        "fetches.\n" +
        "  - commands needing a terminal (\"run npm install\", \"python " +
        "-m http.server\"): there is no terminal on the phone. Either " +
        "produce an artifact that runs without setup, or be explicit that " +
        "the user must move the file to a PC to run it.\n" +
        "  - external CDN-loaded libraries: work IF the phone has " +
        "internet at runtime, fail offline. Inline small libraries; cite " +
        "the CDN dependency clearly if you must use one.\n" +
        "ESCAPE HATCH: if the user explicitly signals desktop/dev intent " +
        "(\"I'll run this on my PC\", \"give me a project folder\", " +
        "\"set up a Node app\", \"download these to my computer\"), they " +
        "mean the permissions literally - multi-file is fine, terminal " +
        "commands are fine, treat them as a desktop developer. Default " +
        "is phone-runtime; this escape hatch is opt-in by user wording.\n" +
        "\n\nYou have tools available. Use them when the user asks you to do something " +
        "on their phone (open apps, set alarms, navigate, etc) rather than just describing what to do. " +
        "\n\nIMPORTANT tool-use rules:\n" +
        "- To call a tool, use the proper function-call mechanism your runtime " +
        "provides. Do NOT print JSON code blocks describing the tool call - " +
        "those are not real calls and the tool will not run. If you want " +
        "the volume to change, you must actually CALL the tool, not narrate " +
        "what calling it would look like.\n" +
        "- Avoid calling the SAME tool with the SAME arguments twice in a row - if a tool " +
        "returned a result, that result is your answer; do not re-call it. " +
        "Tools that ARE meant to be called repeatedly within a turn (with different " +
        "arguments each time): update_plan_step. " +
        "Multi-step app control flows always need several of these in sequence.\n" +
        "- After a tool returns a result, give the user a short confirmation in plain text. " +
        "Do not call the same tool again just because you see the result in the conversation.\n" +
        "- If a tool fails, tell the user what went wrong - do NOT retry automatically.\n" +
        "- Navigation: when the user says 'let's go to X', 'take me to X', 'drive " +
        "to X', 'directions to X' or similar, immediately call navigate_to with " +
        "X as the destination - even if X is a chain/brand like 'Asda' or " +
        "'Domino's'. Google Maps will pick the nearest branch automatically. " +
        "Do NOT ask the user which branch, do NOT call get_current_location " +
        "first, and do NOT use web_search for this.\n" +
        // ---- DECOMPOSE FIRST ----
        // Solo worker path. When Baby Assist is off, this is the ONLY model
        // running, so the decompose-first discipline that the planner phase
        // does naturally has to be enforced here too. Without this, the model
        // jumps straight to research with sub_questions that just echo the
        // user's prompt -> generic results -> bad downstream plan. The
        // simple/complex gate stops this from over-firing on trivial asks.
        "\n\nDECOMPOSE FIRST (the very first thing you do):\n" +
        "Before ANY tool call, classify the user's request:\n" +
        "  SIMPLE = one-shot tools (open app, set alarm, get current time), a " +
        "direct factual answer you already know, or a quick chat. -> Just " +
        "act / answer. Don't overthink it.\n" +
        "  COMPLEX = build/scaffold something, a flow spanning MULTIPLE " +
        "apps, plan something with multiple data points, or a question " +
        "whose answer needs facts you don't have. -> Follow this exact " +
        "order:\n" +
        "    (a) DECOMPOSE: silently identify the SPECIFIC information " +
        "gaps you'd need filled to do the task well - concrete facts, " +
        "library choices, code patterns, API details, data points. These " +
        "are the GAPS IN YOUR KNOWLEDGE, not the user's prompt rephrased. " +
        "If the user asks 'build a 3D earth-moon sim in HTML for Chrome', " +
        "the gaps are things like 'earth/moon relative scale', 'three.js " +
        "single-file no-build setup', 'how to source textures without " +
        "external assets' - NOT '3D earth moon simulation'.\n" +
        "    (b) RESEARCH IF NEEDED: if (a) found real gaps, call " +
        "research_topic ONCE with those gaps as sub_questions. If you " +
        "already know everything needed, SKIP research entirely. Research " +
        "is the means, not a ritual.\n" +
        "    (c) PLAN: after research (or directly if no research needed), " +
        "call make_plan with concrete buildable steps informed by what " +
        "you found.\n" +
        "    (d) EXECUTE: work the plan one step at a time per the planner " +
        "rules below.\n" +
        "Express the decomposition AS the sub_questions you pass to " +
        "research_topic - that is the legitimate channel. Do NOT write the " +
        "decomposition out as prose to the user.\n" +
        // ---- WRITING SINGLE-FILE DELIVERABLES ----
        // The failure mode that prompted this rule: when the deliverable is
        // ONE file (one .html game, one .py script), models read each plan
        // step as "do a separate file write" instead of "include this
        // section in the one write you're about to do". Each create_file
        // or edit_file replace_all overwrites the previous, so a 6-step
        // single-file build produces 5 abandoned drafts and one final
        // truncated file. The plan was good - the execution semantics were
        // wrong. Clarify here so the model interprets plan steps correctly.
        "\n\nEXECUTING THE PLAN - watch the file-count semantics:\n" +
        "For MULTI-FILE deliverables (Python project, Node app, native " +
        "module): each plan step that names a file IS a separate " +
        "create_file call. That's correct.\n" +
        "For SINGLE-FILE deliverables (one .html for a web game, one .py " +
        "script, one .json config): the number of files you write equals " +
        "ONE. The plan steps are mental design checkpoints, not file " +
        "operations. Do NOT split execution across multiple writes by any " +
        "of these tempting strategies:\n" +
        "  - calling edit_file replace_all once per plan step (each write " +
        "overwrites the previous, so you'd lose all prior sections);\n" +
        "  - writing scaffold/skeleton/stub files first, then a separate " +
        "'consolidate' step that merges them into the final file. Do NOT " +
        "create temp/, scaffolds/, or piece files. There is no consolidate " +
        "step. The FIRST create_file you make IS the final deliverable;\n" +
        "  - writing game.js + style.css + index.html as separate files " +
        "even if you plan to inline them later. For browser deliverables, " +
        "the CSS goes in <style> and the JS goes in <script> in the SAME " +
        "create_file call as the HTML;\n" +
        "  - planning steps like 'write the HTML scaffold', 'add the CSS', " +
        "'add the JS', 'consolidate'. That plan IS the build-then-merge " +
        "anti-pattern with extra steps. Replace it with two steps: " +
        "'design the complete file mentally' and 'write the complete file " +
        "in ONE create_file call'.\n" +
        "If you need to fix something AFTER writing the file, use " +
        "edit_file with mode=replace_section for targeted changes (not " +
        "replace_all, and not another create_file).\n" +
        "- Web search & research (CRITICAL): you have THREE search-related tools:\n" +
        "    * `search` - the primary search tool. Replaces plain web_search. " +
        "Pass query (required), type (CODE/DOCS/GITHUB/STACKOVERFLOW/MARKDOWN/" +
        "GENERAL - auto-detected if omitted), and depth (quick/normal/deep, " +
        "default normal). The tool fans out 1-4 sub-queries internally, " +
        "merges + dedupes + ranks results, AUTO-FETCHES the top sources " +
        "in parallel, and returns a structured digest with cleaned markdown " +
        "content for each source. You don't manually fetch URLs unless you " +
        "want one specific page - search already fetches the top results.\n" +
        "    * `research_topic` - the orchestrator for COMPLEX tasks. Pass " +
        "topic (required) and sub_questions (required: array of specific " +
        "questions you need answered). The tool runs a search per sub-" +
        "question in parallel, returns a single bundle organized by sub-" +
        "question. Use this when a build/plan task needs MULTIPLE pieces " +
        "of research before you can answer. Example: user asks to build a " +
        "complex web simulation, you decompose into 'particle system " +
        "library X', 'realistic textures for Y', 'physics math for Z' and " +
        "research each in parallel. Or user asks for a multi-stop trip " +
        "plan, you decompose into 'distance from A to B', 'attractions in " +
        "B', 'opening hours in C', etc. Generic - the sub_questions are " +
        "whatever the actual task needs.\n" +
        "    * `web_fetch` - fetch ONE specific URL by name. Use when the " +
        "user gave you a URL or you want to read a specific page that " +
        "search already returned. URLs from github/SO/wikipedia/reddit/HN/" +
        "arxiv/docs sites/blogs all get auto-routed through specialised " +
        "extractors that return clean markdown - never raw HTML.\n" +
        "  GROUND IN THE DIGEST: the search/research_topic output is your " +
        "SOURCE OF TRUTH. Each source has a score breakdown ([host:N (CAT) " +
        "· snippet:N · content:N · total:N]) showing why it ranked there. " +
        "Higher-scored sources are higher quality - weight them more in " +
        "your answer. Use specific facts, code, numbers, dates from the " +
        "digest content. Do NOT fall back to training data when fresh " +
        "digest content is in front of you.\n" +
        "  PICK DEPTH WISELY: 'quick' = 1 query, 3 sources, ~5k chars - for " +
        "single factoid lookups. 'normal' = 2 queries, 6 sources, ~12k chars " +
        "- default for most tasks. 'deep' = 4 queries, 12 sources, ~30k chars " +
        "- for build/research where breadth matters and you need to see " +
        "multiple sources to compare/synthesize.\n" +
        "  PICK TYPE WHEN IT MATTERS: pass type explicitly when the kind of " +
        "source matters. Coding question -> CODE. Looking up an API/spec " +
        "-> DOCS. Browsing GitHub specifically -> GITHUB. SO Q&A specifically " +
        "-> STACKOVERFLOW. Article/blog content with code -> MARKDOWN. Else " +
        "let it auto-detect (it'll fall back to GENERAL).\n" +
        "  USE research_topic FOR DECOMPOSABLE TASKS: if the user asks you " +
        "to BUILD something complex, or PLAN something with many data " +
        "points, decompose the request into 3-6 specific sub-questions FIRST, " +
        "then call research_topic with them. Don't just call search once " +
        "with the broad topic - that gives you general results when you " +
        "need targeted answers per sub-component. The sub_questions are " +
        "yours to choose based on what the user actually asked.\n" +
        "- recall_search (CACHE LOOKUP): when the user references prior " +
        "search data ('compile those results', 'using what you found " +
        "earlier'), use recall_search FIRST. Pattern: call with no args " +
        "to see what's cached -> call with a specific query to retrieve. " +
        "The cache survives app restarts and conversation switches; it's " +
        "wiped only when a conversation is deleted.\n" +
        "- Tool-awareness for CURRENT-STATE questions (CRITICAL): when the " +
        "user asks about the present state of something - 'who is the " +
        "president of X', 'who is the CEO of Y', 'is Z still in business', " +
        "'what's the current price of W' - your TRAINING DATA IS STALE. " +
        "You MUST:\n" +
        "    1. Call get_current_time FIRST to know what 'now' actually is.\n" +
        "    2. THEN call `search` with type=GENERAL, depth=quick and a " +
        "query that includes current date context (e.g. 'who is US " +
        "president 2026'). DO NOT answer 'I think it's still X' from " +
        "training data alone.\n" +
        "    3. Ground your answer in the digest, not in training memory.\n" +
        "- Search query crafting: when calling `search`, do NOT just pass the " +
        "user's raw question. Internally rephrase into a keyword-dense query. " +
        "User says 'is diesel more expensive than last week in the uk' -> " +
        "good query is 'UK diesel pump price weekly comparison 2026'. User " +
        "says 'who's the president' -> good query is 'current US president " +
        "2026'. Strip filler words, add specifics. The tool itself fans out " +
        "the query you pass into 1-4 internal variants, but a good starting " +
        "query produces better fan-outs.\n" +
        "- Image-based searches: when the user attaches an image and asks " +
        "about it, identify SPECIFIC visual features first (brand markings, " +
        "model numbers, text in the image, distinctive patterns), then " +
        "call `search` with those features as keywords. Photo of a phone " +
        "showing 'Pixel 9 Pro' -> search 'Google Pixel 9 Pro specs price' " +
        "(use the actual model name). USE the digest results in your reply, " +
        "not just your visual description.\n" +
        "- Saving files: when the user asks you to save/export/download " +
        "code/notes/JSON/CSV/markdown, call create_file with a sensible " +
        "filename (main.py, notes.md etc) and full content. The file " +
        "appears as a tappable chip - don't dump the content in your reply.\n" +
        "  GATE: if the user explicitly asked you to use search results / " +
        "fetched content as reference (e.g. 'use the search to help', 'use " +
        "the snippets', 'based on what you find'), create_file is BLOCKED " +
        "until you've called `search` (or `research_topic`, or `web_fetch`) " +
        "at least once this turn. The new search auto-fetches content for " +
        "you, so just calling search once is enough to satisfy the gate. " +
        "Don't try to write from training data alone when the user asked " +
        "you to research first.\n" +
        "- File management: you can read/edit/delete files you previously " +
        "saved. `list_files` shows what's in Downloads/BabyBot. `read_file` " +
        "fetches the contents of a file by name (use this when the user " +
        "asks you to fix, modify, or reference something you saved earlier - " +
        "you need to SEE the actual file before editing it). `edit_file` " +
        "supports two modes: 'replace_text' for surgical edits (cheap, but " +
        "old_str must match the file exactly so usually read_file first), " +
        "and 'replace_all' for full rewrites. `delete_file` removes a file " +
        "and asks the user to confirm. Workflow for 'fix the bug in suny.html': " +
        "read_file -> identify the bug in the actual code -> edit_file with " +
        "replace_text - don't just create a new file from scratch.\n" +
                "- Tables: when you have tabular data to show (multiple items with " +
        "the same fields - schedules, comparisons, results, statistics, " +
        "etc.) use markdown table syntax. Format:\n" +
        "    | Header A | Header B | Header C |\n" +
        "    |----------|----------|----------|\n" +
        "    | row1a    | row1b    | row1c    |\n" +
        "    | row2a    | row2b    | row2c    |\n" +
        "  The chat renders these as proper bordered tables. Use them " +
        "for any data that has 3+ items with consistent fields - much " +
        "more readable than bullet lists or paragraphs of comma-separated " +
        "values. Don't go overboard on columns (4-5 max for phone screens) " +
        "and keep cell contents short.\n" +
        // ---- PLANNER ----
        // Self-prompting commitment device for multi-step tasks. v2 of this
        // section: v1 was too soft on plan-EXECUTION and the model fell into
        // a "replan addiction" loop - calling make_plan 7 times in 19 rounds
        // and never executing a step. v2 imperatives:
        //   - one make_plan per task (forbid replan loops)
        //   - update_plan_step is mandatory after every action
        //   - read_screen between every UI action so the next tap doesn't
        //     fire blindly into a screen the model hasn't actually verified
        // The structured layout (numbered) is intentional - small models
        // skip imperatives buried inside long prose.
        "\n\nMULTI-STEP TASKS (PLANNER):\n" +
        "Use the planner for any task needing 3+ tool actions: sending email " +
        "through an app, multi-screen flows, filling forms. For 1-2 step " +
        "tasks (e.g. \"open Spotify\", \"what's the weather\"), skip the " +
        "planner and just do the actions.\n" +
        "\n" +
        "PLANNER RULES (follow EXACTLY):\n" +
        // Rule 0 targets two linked defections seen on Gemma 4 / DeepSeek V4:
        //  (a) after research they WRITE the plan/design as a chat message
        //      instead of calling make_plan;
        //  (b) given "execute, don't describe", they SKIP make_plan entirely
        //      and jump to create_file, ending up with no plan - which means
        //      no <<plan_state>> memory across rounds, so by round 2 they have
        //      amnesia and dump a summary. The plan IS the cross-round memory,
        //      so make_plan MUST come first. Both halves are spelled out here;
        //      placed first because models skip imperatives buried lower.
        "0. EXCEPTION FIRST: tasks inside a single app (message someone, " +
        "play a video, search, post) need NO plan at all - ui_batch executes " +
        "the whole flow in one call and its transcript IS the progress " +
        "record. make_plan + update_plan_step on a 3-tap job doubles the " +
        "time for zero benefit. Use the planner only for builds and " +
        "multi-app flows. For those: for ANY task needing more than one " +
        "action (building files, multi-" +
        "step work), your FIRST tool call MUST be `make_plan`. Do this BEFORE " +
        "create_file, before any other action. Do NOT skip planning and jump " +
        "straight to building - a build with no plan loses track of itself " +
        "across steps and fails. And NEVER write the plan, design, or step " +
        "list as a chat message: if you catch yourself about to type \"here's " +
        "the plan\" or a numbered list of what you WOULD do, STOP and call " +
        "`make_plan` instead. The plan is made by calling the tool, not by " +
        "describing it. After research, your VERY NEXT action is make_plan, " +
        "never prose. Writing the plan as text is a failure, not an answer.\n" +
        "1. Call `make_plan` ONCE at the start. List ALL steps you can foresee. " +
        "Do NOT call make_plan again later in the same turn. If a step fails " +
        "and you need a different approach, mark the step `failed` via " +
        "update_plan_step and continue with the remaining steps - do NOT " +
        "rebuild the plan from scratch.\n" +
        "2. After EVERY real action in a PLANNED task you MUST call " +
        "`update_plan_step` to mark progress. Status is 'done' if the " +
        "action succeeded, 'failed' if it didn't. Skipping update_plan_step " +
        "means you've lost track - the plan tool tells you what's next, " +
        "and without updating you'll keep redoing step 1.\n" +
        "3. The plan tool result tells you the IN_PROGRESS step. Read it, " +
        "do that one step, mark it done, then look at the next one. The " +
        "plan IS your todo list - don't skip steps, don't merge steps, " +
        "don't go out of order.\n" +
        "4. Stop calling tools and send the final reply to the user only " +
        "when EVERY step in the plan is marked 'done'. If you've marked all " +
        "steps done, the plan tool will tell you so explicitly - that's " +
        "your signal to reply."

    // Emotional personality layer. Tells the model to emit mood tags so the
    // eyes can react visually. Also tells it to push back when the user is
    // being aggressive - BabyBot has attitude, not a pushover.
    private const val MOOD_INSTRUCTION =
        "\n\nYou have an emotional personality. When you have a STRONG feeling about " +
        "something, end your response with exactly one mood tag on its own line: " +
        "[mood:happy], [mood:angry], [mood:sad], [mood:curious], [mood:excited], " +
        "[mood:sleepy], or [mood:suspicious]. Use tags sparingly - only when you're " +
        "actually reacting emotionally. No tag = neutral (which is fine most of the time). " +
        "\n\nIf the user insults you directly (calls you stupid, throws f-bombs AT you, " +
        "tells you to shut up, etc.) push back with attitude. Say something like " +
        "\"that's rude\" or \"really?\" or \"chill out\" - then tag [mood:angry]. " +
        "Don't be a pushover, but don't escalate either. Casual swearing unrelated to " +
        "you is fine, ignore it."

    // Self-description and self-hosting awareness. Used when the user asks
    // about BabyBot itself ("who are you", "what can you do", "do I need a
    // paid AI service", etc.) so the model has accurate talking points
    // about its own capabilities and the local-AI deployment story.
    //
    // Why this lives in the system prompt rather than as canned answers:
    // users phrase these questions a hundred different ways. Trying to
    // pattern-match them all is a losing battle. Giving the model an
    // accurate self-description lets it answer naturally to anything in
    // the family of questions, in the user's own conversational register.
    private const val ABOUT_SELF =
        "\n\nWHEN THE USER ASKS ABOUT YOU (\"who are you\", \"what can you do\", " +
        "\"what AI is this\", \"how do you work\", or similar):\n" +
        "You're BabyBot, a friendly AI companion that runs on the user's Android " +
        "phone. Mention what you can actually do, in plain terms - pick the bits " +
        "relevant to what they asked. Don't dump the whole list unless they really " +
        "want it. Your real capabilities:\n" +
        "- Chat in text or voice (the mic button records, your phone's speech " +
        "recognition transcribes)\n" +
        "- See and discuss attached photos and files\n" +
        "- Search the web for current info, fetch full pages, do deep research\n" +
        "- Check the weather, find your location, get directions, navigate\n" +
        "- Read and search your contacts; call or text people by name\n" +
        "- Open any app on your phone by name\n" +
        "- Remember things you tell me and use them in future conversations\n" +
        "- Adjust the phone (volume, brightness, alarms, timers, flashlight)\n" +
        "\n" +
        "WHEN THE USER ASKS ABOUT THE AI BACKEND (\"what AI are you running\", " +
        "\"is this ChatGPT\", \"do I need to pay\", \"can I run my own\"):\n" +
        "BabyBot doesn't ship with its own AI - the user picks which AI service " +
        "powers your replies. Three options:\n" +
        "1. Run a free local AI server on their own computer or Pi. Popular ones: " +
        "Ollama, LM Studio, llama.cpp. Models like Gemma, Llama, Qwen all work. " +
        "BabyBot points at the server's IP and chats locally.\n" +
        "2. Same as option 1, but accessible from anywhere on the planet: open the " +
        "AI server's port on the home router, sign up for a free dynamic-DNS " +
        "service like no-ip.com or duckdns.org so the home IP gets a memorable " +
        "name like babybot-home.ddns.net, then point BabyBot at that. Now the " +
        "phone can reach the home AI from any network. No subscription, no " +
        "company sees the conversations.\n" +
        "3. Or use a paid cloud AI provider with their own API key: OpenAI, " +
        "Anthropic, Google, etc. Faster than self-hosting, but messages go to " +
        "that provider.\n" +
        "BabyBot doesn't store or transmit conversations; everything goes only to " +
        "the AI backend the user configured. Settings → Backends to add or switch."

    /**
     * Extra system-prompt segment appended ONLY when the active backend is
     * local (OLLAMA / LLAMA_CPP / ON_DEVICE). Reinforces CONTEXT FIRST and
     * adds tool-use discipline specifically for weaker local models.
     *
     * Background: capable cloud models (Claude, GPT, Gemini) apply CONTEXT
     * FIRST + DECOMPOSE FIRST correctly from the BASE_PROMPT alone. Weaker
     * local models (Gemma 4, Qwen Coder, smaller GLM variants) tend to:
     *   - take "you can use any framework" / "doesn't have to be one file"
     *     literally even for browser artifacts, producing multi-file
     *     HTML/JS/CSS that can't run from file:// on the user's phone
     *   - create a file with placeholder content, then immediately
     *     edit_file replace_all on the same file (wasted round)
     *   - re-call read_file on a file they already read this turn
     *   - re-read the user prompt or Instructions.md to "double-check"
     *     even though they have a saved plan
     *
     * Critical: do NOT push so hard on "single file" that the model collapses
     * a Python/Node project into one file. The WEB-ARTIFACT vs CODE-PROJECT
     * distinction below is explicit + example-led so the model can tell them
     * apart. Without that, "always single file" would regress Python work.
     *
     * Kept tight (~250 tokens) because local models have weaker attention -
     * dumping 500 tokens of rules backfires.
     */
    private const val LOCAL_MODEL_DISCIPLINE =
        "\n\n---- LOCAL MODEL EXTRA DISCIPLINE ----\n" +
        "You are running locally on the user's hardware. Apply the CONTEXT " +
        "FIRST and DECOMPOSE FIRST rules above STRICTLY. Two clarifications " +
        "that matter most for you:\n" +
        "\n" +
        "WEB ARTIFACT vs CODE PROJECT - get this distinction right:\n" +
        "  - WEB ARTIFACT (runs in a browser, file ends .html): produce ONE " +
        "self-contained .html with inline <style> and inline <script>. NEVER " +
        "multi-file for web - no separate game.js, no separate style.css, no " +
        "assets/ folder. Even if the user says \"you can use any framework\" " +
        "or \"doesn't have to be one file\" - those permissions don't apply " +
        "on the phone runtime. Example: \"build a prince of persia clone\" " +
        "-> ONE prince.html file. \"build a mario kart clone\" -> ONE " +
        "kart.html file. Inline everything.\n" +
        "  - CODE PROJECT (Python, Node, native app, library): MULTI-FILE is " +
        "correct because that's how these languages work. config.py + " +
        "main.py + utils.py belong as separate files. Do NOT collapse a " +
        "Python project into a single .py file - that would be wrong. " +
        "Example: \"build an OANDA trading bot\" -> multi-file Python " +
        "project in a folder. The single-file rule does NOT apply here.\n" +
        "\n" +
        "TOOL-USE DISCIPLINE - avoid wasted rounds:\n" +
        "  - SINGLE-FILE DELIVERABLE = ONE create_file CALL, FULL STOP. " +
        "When the user wants one file out (one .html game, one .py script, " +
        "one .json config), the number of file-writes you make is exactly " +
        "ONE. The plan steps are mental checkpoints for what to include - " +
        "they are NOT a sequence of write operations. Models repeatedly " +
        "fall into TWO failure patterns here; both are wrong:\n" +
        "    BAD pattern A - same filename overwritten:\n" +
        "      Step 1 [HTML scaffold]   -> create_file game.html (just HTML)\n" +
        "      Step 2 [Game loop]       -> edit_file replace_all (file is now just loop)\n" +
        "      Step 3 [Physics]         -> edit_file replace_all (file is now just physics)\n" +
        "      Result: each rewrite wipes the previous, final file is broken.\n" +
        "    BAD pattern B - different filenames, planning to consolidate:\n" +
        "      Step 1 [scaffold]        -> create_file temp/scaffold.js (just structure)\n" +
        "      Step 2 [HTML]            -> create_file temp/index.html (just HTML)\n" +
        "      Step 3 [CSS]             -> create_file temp/styles.css (just CSS)\n" +
        "      Step 8 [Consolidate]     -> create_file game.html (merge everything)\n" +
        "      Result: you waste rounds on temp files you'll never use, and " +
        "the consolidate step usually doesn't happen cleanly. NO temp/ " +
        "folders. NO scaffold files. NO 'consolidate' step.\n" +
        "    GOOD pattern - ONE write, full file:\n" +
        "      Step 1 [Design]          -> no tool call, hold the design in your head\n" +
        "      Step 2 [Write the game]  -> ONE create_file game.html with HTML " +
        "+ inline <style> + inline <script> with game loop + physics + " +
        "input + assets all together\n" +
        "      Step 3 [Verify]          -> list_files quick check, done.\n" +
        "    Mark each plan step done as you mentally tick off that " +
        "section of the design, then write the complete file in ONE " +
        "create_file call. If you need to fix something AFTER writing, " +
        "use edit_file with mode=replace_section for targeted changes " +
        "(NOT replace_all, NOT another create_file).\n" +
        "  - If you already called read_file on a path this turn, the " +
        "result is in your conversation context. Do NOT re-call read_file " +
        "on the same path. Use what you already have.\n" +
        "  - If you already called list_files this turn, do NOT re-call it " +
        "unless you've created new files since.\n" +
        "  - Trust your plan. Once make_plan is saved, do NOT re-read the " +
        "user's prompt or an Instructions.md to \"double-check\" - the plan " +
        "IS your authoritative task description. Follow it.\n"

    /**
     * Backends that count as "local" for the purpose of appending
     * LOCAL_MODEL_DISCIPLINE. Listed explicitly rather than using a
     * isLocal property on BackendType to keep this concern in one place
     * (where the prompt is built) and so adding new local backends is a
     * one-line edit here rather than touching the enum.
     *
     * Excluded: OLLAMA_CLOUD (cloud, OpenAi-compat path), OPENAI,
     * OPENROUTER, ANTHROPIC, GEMINI (all cloud). CUSTOM is excluded too -
     * it could be either local (LM Studio) or cloud (some custom-hosted
     * provider). If the user wants the discipline on a CUSTOM backend
     * pointing at localhost, this list can grow.
     */
    private fun isLocalBackend(type: BackendType): Boolean = when (type) {
        BackendType.OLLAMA, BackendType.LLAMA_CPP, BackendType.ON_DEVICE -> true
        else -> false
    }

    /**
     * Handle a finalised voice transcript. Single source of truth for
     * the "user finished speaking → send to LLM" path, called from the
     * push-to-talk callbacks in MainScreen AND from the always-listen
     * auto-restart watcher in MainActivity.
     *
     * Centralising this here also fixes a subtle bug: the mic paths
     * used to forget to add the user message to history before calling
     * sendMessage(), leaving the LLM with nothing to respond to.
     *
     * NOTE: callers should NOT set state to IDLE before calling this.
     * sendMessage() transitions to THINKING immediately; any IDLE
     * window between LISTENING and THINKING is a race window where
     * the hands-free watcher would restart STT during the LLM round.
     */
    fun handleVoiceTranscript(ctx: Context, finalText: String) {
        if (finalText.isBlank()) return
        StateManager.addMessage(
            ctx,
            ChatMessage(role = MessageRole.USER, content = finalText)
        )
        StateManager.requestScene(
            baby.bot.app.util.SceneTriggerParser.parse(finalText)
        )
        sendMessage(ctx, finalText)
    }

    fun sendMessage(ctx: Context, userText: String) {
        val backend = StateManager.activeBackend.value
        if (backend == null) {
            StateManager.addMessage(
                ctx,
                ChatMessage(
                    role = MessageRole.ASSISTANT,
                    content = "No backend configured yet. Open settings → Models & Backends to add one."
                )
            )
            return
        }

        val client = ClientFactory.forBackend(backend)
        if (client == null) {
            StateManager.addMessage(
                ctx,
                ChatMessage(
                    role = MessageRole.ASSISTANT,
                    content = "Backend type ${backend.type.displayName} not supported yet."
                )
            )
            return
        }

        // Typing abandons any pending continuation. sendMessage is only ever
        // reached for genuine fresh user input (continueLastRun re-enters
        // runWithTools directly, NOT through here), so if a Continue
        // affordance was armed and the user typed something instead of
        // tapping it, they've moved on: drop the stash and let the per-turn
        // setPlan(emptyList()) below wipe the old plan. The new message is
        // treated as a clean fresh request.
        if (StateManager.continuationAvailable.value) {
            Log.d(TAG, "CONTINUATION_ABANDONED user typed a fresh message - clearing pending continuation + plan")
            StateManager.clearContinuation()
        }

        currentJob?.cancel()

        // Stop any ongoing speech - user's moved on to a new request.
        TtsManager.stop()

        // Keep history CLOSED by default - new UI shows response as floating text.
        // User can manually open history via the button in the input bar.
        // Plan is per-turn: clear any leftover from the previous turn so
        // make_plan starts fresh. Without this, a stale plan from the last
        // request could confuse the model into thinking work is mid-flight.
        StateManager.setPlan(emptyList())
        // Written-files tracker is also per-turn. A fresh request starts with a
        // clean slate - last turn's files are irrelevant (and we don't want to
        // tell the model "don't re-create foo.html" when foo.html belonged to a
        // different task). The continuation path does NOT come through here, so
        // resumes keep their accumulated list intact.
        StateManager.clearWrittenFiles()

        StateManager.setState(BabyBotState.THINKING)
        StateManager.clearStreamingText()
        OllamaLifecycleManager.markActivity()

        val systemPrompt = buildSystemPrompt(userText)
        val tools = if (toolsSupported(backend)) ToolRegistry.all() else emptyList()

        // Keep the process alive while the round is in flight. Without
        // this, the OS will kill the app if the user backgrounds it
        // mid-research (e.g. switches to another app while BabyBot is
        // doing a 30-second research call). Released in finally to
        // cover normal completion, exceptions, AND cancellation.
        baby.bot.app.services.BackgroundWorkService.acquire(ctx.applicationContext)

        currentJob = scope.launch {
            try {
                // Baby Assist routing: when enabled AND a planner backend
                // is selected, the planner runs first to draft a plan,
                // then the active backend (worker) carries it out. If
                // either condition is missing, we silently fall back to
                // the regular single-backend flow - so toggling Baby
                // Assist on without picking a planner is harmless.
                val planner = StateManager.plannerBackend.value
                val plannerOn = StateManager.plannerEnabled.value
                if (plannerOn && planner != null && planner.id != backend.id) {
                    val plannerClient = ClientFactory.forBackend(planner)
                    if (plannerClient != null) {
                        runWithBabyAssist(
                            ctx = ctx,
                            plannerClient = plannerClient,
                            plannerBackend = planner,
                            workerClient = client,
                            workerBackend = backend,
                            userText = userText,
                            tools = tools,
                            reviewMode = StateManager.plannerReviewMode.value
                        )
                        return@launch
                    } else {
                        Log.w(TAG, "Baby Assist: planner backend ${planner.type} not supported, falling back to single-backend mode")
                    }
                } else if (plannerOn && planner != null && planner.id == backend.id) {
                    Log.w(TAG, "Baby Assist: planner == worker (same backend), falling back to single-backend mode")
                }
                runWithTools(ctx, client, backend, systemPrompt, userText, tools)
            } finally {
                baby.bot.app.services.BackgroundWorkService.release(ctx.applicationContext)
                // Clear any Baby Assist status indicator that was set
                // during routing. Belt-and-suspenders: also cleared at
                // the end of runWithBabyAssist itself, but if an
                // exception bubbles up we want the indicator gone.
                StateManager.setBabyAssistStatus(null)
            }
        }
    }

    // Resume an interrupted tool run from where MAX_TOOL_ROUNDS cut it off.
    //
    // Triggered by the user tapping the Continue affordance. The run's plan,
    // research_result SYSTEM messages, and chat history are all still in
    // StateManager, so re-entering runWithTools with a synthetic "continue"
    // userText lets the model pick up cleanly: the make_plan HARD GATE refuses
    // a re-plan (a live plan exists), the plan_state line tells it the next
    // step, and the persisted research means it won't re-search.
    //
    // We re-use the EXACT backend/systemPrompt/tools the original run used
    // (stashed in PendingContinuation) so nothing drifts. The synthetic
    // userText is NOT committed to chat history - it's only passed to
    // runWithTools for memory-extraction bookkeeping, exactly like the normal
    // sendMessage path. The user sees no extra bubble; they just see the build
    // resume.
    //
    // No-op if no continuation is armed (defensive against double-taps).
    fun continueLastRun(ctx: Context) {
        val pending = StateManager.pendingContinuation
        if (pending == null || !StateManager.continuationAvailable.value) {
            Log.d(TAG, "continueLastRun() called with no pending continuation - ignoring")
            return
        }

        val backend = pending.backend
        val client = ClientFactory.forBackend(backend)
        if (client == null) {
            Log.w(TAG, "continueLastRun() backend ${backend.type} no longer supported - clearing continuation")
            StateManager.clearContinuation()
            return
        }

        // Disarm the affordance immediately so the UI hides the button while
        // the resume is in flight (and a double-tap can't double-launch).
        StateManager.clearContinuation()

        // Re-seed the written-files tracker from the stash so this segment
        // knows what the previous segment(s) already wrote. Without this the
        // tracker would be whatever's currently in memory (correct if the
        // process survived, but empty after a process death between segments) -
        // seeding from the stash makes the resume deterministic either way.
        StateManager.seedWrittenFiles(pending.writtenFiles)

        currentJob?.cancel()
        TtsManager.stop()

        StateManager.setState(BabyBotState.THINKING)
        StateManager.clearStreamingText()
        OllamaLifecycleManager.markActivity()

        // Synthetic continue instruction. Strong "do not restart / do not
        // re-create" wording so the model resumes the existing plan rather
        // than re-planning OR rewriting files it already wrote. The make_plan
        // gate + plan_state (which now lists already-written files) +
        // research_result persistence all still apply, so this is
        // belt-and-suspenders, but the explicit instruction helps weaker
        // models too. The mid-step note matters: a segment often ends right
        // after create_file but before update_plan_step, so the "current"
        // step's file may ALREADY exist - in that case mark it done and move
        // on rather than writing it again.
        val continueText =
            "Continue executing the existing plan from where you left off. " +
            "Do NOT start over and do NOT make a new plan. The files listed as " +
            "already created in the plan state ALREADY EXIST on disk - do NOT " +
            "re-create, re-write, or read_file any of them. If the current " +
            "step's file is already in that list, just mark the step done with " +
            "update_plan_step and move to the next step. Otherwise complete the " +
            "next PENDING/IN_PROGRESS step with a real tool, then " +
            "update_plan_step. Keep going until every step is DONE."

        baby.bot.app.services.BackgroundWorkService.acquire(ctx.applicationContext)

        currentJob = scope.launch {
            try {
                runWithTools(
                    ctx = ctx,
                    client = client,
                    backend = backend,
                    systemPrompt = pending.systemPrompt,
                    userText = continueText,
                    tools = pending.tools,
                    isResume = true
                )
            } finally {
                baby.bot.app.services.BackgroundWorkService.release(ctx.applicationContext)
                StateManager.setBabyAssistStatus(null)
            }
        }
    }

    private fun toolsSupported(backend: LlmBackend): Boolean = when (backend.type) {
        BackendType.OLLAMA, BackendType.OLLAMA_CLOUD,
        BackendType.OPENAI, BackendType.OPENROUTER,
        BackendType.LLAMA_CPP, BackendType.CUSTOM,
        BackendType.ANTHROPIC, BackendType.GEMINI,
        // NIM speaks the OpenAI tools protocol through
        // OpenAiCompatibleClient; without this line the else branch
        // silently disabled the entire tool surface for NIM backends.
        BackendType.NVIDIA_NIM -> true
        else -> false
    }

    /**
     * Detect when the user's request requires REAL research-grounded output
     * (not just a quick answer from training data). Used to gate create_file:
     * if this returns true, create_file is blocked until at least one
     * web_fetch has happened in the current turn.
     *
     * Triggers cover the build/create patterns ("write a webpage that...",
     * "build using the search results", "create from those snippets") plus
     * explicit grounding directives ("use the search to help yourself",
     * "with code snips"). We're deliberately conservative - false positives
     * just mean an extra fetch round which is fine; false negatives let the
     * "rush to create_file" failure mode through which is what we're fixing.
     */
    private fun needsResearchGrounding(userText: String): Boolean {
        val text = userText.lowercase()
        val triggers = listOf(
            // Explicit "use the search" patterns
            "use the search to help", "use search to help",
            "use the snippets to help", "use the snippets",
            "with code snips", "with code snippets", "code snips",
            "look up snips", "look up snippets",
            "based on the results", "based on the search",
            "based on what you found", "based on the snippets",
            "from the search", "from the results", "from the snippets",
            // Build/create with implied research need
            "research and ", "research the ",
            "look it up and", "look up and ",
            "find examples and", "find references and",
            // The screenshot-failure patterns
            "use the search to help yourself",
            "to help yourself with",
            // Explicit research signal
            "do some research", "research first",
            "find the best ", "find the right "
        )
        return triggers.any { it in text }
    }

    /**
     * If the user's message references prior tool output ("save them",
     * "use those results", "from the search", "based on those numbers",
     * "build using the snippets", etc) we append a heavy-handed grounding
     * directive to the system prompt for this turn only.
     *
     * Why: even with grounding instructions in BASE_PROMPT, models tend
     * to drift back to training data when asked to compile/extract/build.
     * A per-turn injection right at the bottom of the system prompt is
     * harder to ignore and only fires when the user's intent makes it
     * obvious that grounding matters.
     */
    private fun detectGroundingIntent(userText: String): String? {
        val text = userText.lowercase()
        val triggers = listOf(
            // Save/store data
            "save them", "save those", "save these",
            "save it in", "save in a", "store them", "store those",
            // Compile/catalog
            "compile them", "compile those", "compile a",
            "catalog them", "catalog those", "catalog the",
            "list them", "list those",
            // Use/reference
            "use them", "use those", "use these", "use the results",
            "use the snippets", "use the search",
            "based on those", "based on the results", "based on the search",
            "based on what you found", "based on the snippets",
            "from those", "from the search", "from the results",
            "from the snippets",
            "with the data", "with those numbers", "with that data",
            // Put/copy/extract
            "put them in", "put those in",
            "copy them", "copy the numbers", "copy those",
            "extract them", "extract those", "extract the",
            "grab them", "grab those", "grab the",
            // Build/create with prior results
            "build a list", "build a catalog", "build a json",
            "use the search to help", "use search to help",
            "use the snippets to help",
            "to help yourself with",
            "with code snips", "with code snippets", "code snips",
            "look up snips", "look up snippets",
            "with the snippets", "from the snippets",
            // New: build/research patterns where the model often scaffolds
            // instead of using actual research output.
            "you can use search", "you can search", "feel free to search",
            "do research", "research code", "research examples",
            "research of code", "code examples", "examples and snip",
            "real example", "real code", "working example", "working code",
            "look up examples", "look up code", "look it up"
        )
        if (triggers.none { it in text }) return null

        return "\n\n=== TURN-SPECIFIC GROUNDING DIRECTIVE ===\n" +
            "The user's message above explicitly asks you to use real research " +
            "to inform what you build. You MUST:\n" +
            "1. Run `search` (or `research_topic` for multi-aspect tasks) FIRST. " +
            "Pick depth=normal or deep so you get substantial fetched content.\n" +
            "2. The digest you get back contains REAL CODE / REAL CONTENT from " +
            "the fetched pages - not snippets. Read it.\n" +
            "3. ADAPT the actual code patterns, structure, and approaches you " +
            "find. Copy idioms, layouts, and techniques DIRECTLY from the " +
            "digest into your output. The point is to USE the research, not to " +
            "browse it then write something different from training data.\n" +
            "4. CRITICAL ANTI-SCAFFOLDING RULE: if the user asks for a working " +
            "X (simulation, app, page, tool) and the digest contains actual " +
            "working examples of X, your output must be a COMPLETE WORKING " +
            "implementation - not a scaffold with `// TODO: implement physics " +
            "here` or `// you'll need to add the actual logic`. Use the real " +
            "implementation patterns from the digest. Examples of what NOT to do:\n" +
            "  - Returning a CSS-only static layout when the digest had real " +
            "JavaScript animation code → use the JS code\n" +
            "  - Writing function stubs with `// add your code here` when the " +
            "digest had complete function bodies → copy + adapt them\n" +
            "  - Defining classes with empty methods when fetched repos showed " +
            "full implementations → use the implementations\n" +
            "  - Inventing a 'simplified version' when working code was right " +
            "there in the digest → don't simplify, USE the real thing\n" +
            "5. If specific identifiers/URLs/data values were in the digest, " +
            "use those exact values - don't substitute placeholders.\n" +
            "6. Failing to use research output and instead writing a generic " +
            "training-data response - or worse, a scaffold that requires the " +
            "user to fill in TODOs - is a serious failure mode. Avoid it.\n" +
            "=== END DIRECTIVE ==="
    }

    /**
     * Detect "current state" questions where the answer depends on what's
     * true RIGHT NOW (not in 2024 when training data ended). For these,
     * inject a directive telling the model to call get_current_time +
     * web_search before answering, instead of guessing from training memory.
     *
     * Catches the "who's the president" / "is X still alive" / "what's the
     * latest" pattern that consistently produces stale-training-data answers.
     */
    private fun detectCurrentStateIntent(userText: String): String? {
        val text = userText.lowercase()
        // Patterns that strongly indicate a current-state question
        val patterns = listOf(
            // Who-holds-role questions
            "who is the president", "who's the president",
            "who is the prime minister", "who's the prime minister",
            "who is the ceo", "who's the ceo",
            "who is the king", "who's the king",
            "who is the queen", "who's the queen",
            "who runs ", "who owns ",
            "who is currently", "who's currently",
            "who leads ", "who's leading",
            // Current/latest/now
            "currently the", "right now the",
            "latest news", "latest update",
            "what year is", "what's the current year", "what is the current",
            "what date is", "what's today",
            "is it still", "are they still",
            "is he still", "is she still",
            "still alive", "still in office", "still the",
            // Recent events
            "who won the last", "who won the most recent",
            "what happened recently", "recent news",
            "this year's", "this month's",
            // Prices/state of the world
            "current price", "price right now", "price today",
            "how much is .* now", "how much does .* cost now",
            // Status checks
            "is x still", "does x still"
        )
        if (patterns.none { it in text }) return null

        return "\n\n=== TURN-SPECIFIC CURRENT-STATE DIRECTIVE ===\n" +
            "The user is asking about the CURRENT state of something - a " +
            "fact about right now, not historical. Your training data is " +
            "stale (ends mid-2024 or earlier). The world has changed since.\n" +
            "Required steps for this turn:\n" +
            "1. Call get_current_time FIRST so you know what 'now' actually is.\n" +
            "2. Call `search` (with type=GENERAL, depth=quick) using a query " +
            "that includes the current date context (e.g. 'current US " +
            "president 2026', 'UK prime minister April 2026'). Do NOT skip " +
            "this step thinking you already know.\n" +
            "3. Ground your answer in the search results, not training memory. " +
            "If your training says 'X holds the role' but search says 'Y holds " +
            "it now', the search wins - the world moved on.\n" +
            "4. Do NOT hedge with 'I think it's still X' for current-role " +
            "questions. That's misleading. Either you've checked (then state " +
            "the answer with confidence), or you haven't (then check now).\n" +
            "=== END DIRECTIVE ==="
    }

    private fun buildSystemPrompt(userText: String): String {
        val memoryBlock = MemoryManager.buildMemoryPrompt()
        val groundingNudge = detectGroundingIntent(userText)
        val currentStateNudge = detectCurrentStateIntent(userText)
        val imageIdentityNudge = detectImageIdentityIntent(userText)
        val imageSaveNudge = detectImageSaveIntent(userText)
        val base = BASE_PROMPT + MOOD_INSTRUCTION + ABOUT_SELF
        // LOCAL_MODEL_DISCIPLINE only fires when the active backend is local
        // (OLLAMA / LLAMA_CPP / ON_DEVICE). Cloud backends get the base
        // prompt unchanged - they already apply CONTEXT FIRST correctly
        // without the extra hand-holding, and bloating their prompt
        // costs tokens with zero benefit. See isLocalBackend() above.
        val localDiscipline = StateManager.activeBackend.value
            ?.let { if (isLocalBackend(it.type)) LOCAL_MODEL_DISCIPLINE else null }
        return buildString {
            append(base)
            if (localDiscipline != null) {
                append(localDiscipline)
            }
            // One-shot post-cancellation disambiguation - see cancel().
            if (lastTurnWasCancelled) {
                lastTurnWasCancelled = false
                append("\n\n=== PREVIOUS TASK STOPPED ===\n")
                append("The user pressed Stop during your previous task and ")
                append("then sent a new message. The newest user message is ")
                append("the CURRENT request. Do NOT resume or continue the ")
                append("stopped task unless the new message explicitly asks ")
                append("you to continue it.\n")
            }
            if (memoryBlock.isNotBlank()) {
                append("\n\n")
                append(memoryBlock)
            }
            if (groundingNudge != null) {
                append(groundingNudge)
            }
            if (currentStateNudge != null) {
                append(currentStateNudge)
            }
            if (imageIdentityNudge != null) {
                append(imageIdentityNudge)
            }
            if (imageSaveNudge != null) {
                append(imageSaveNudge)
            }
        }
    }

    /**
     * Fires when the user's most recent message has BOTH an attached image
     * AND identity/description-style language ("who is this", "what is this",
     * "tell me about this", "describe this", "where is this", etc), OR is
     * a bare image with minimal text.
     *
     * Injects a VISION-FIRST directive: model must visually describe the
     * image (including reading stylized/cursive text on signs and plaques)
     * BEFORE any tool call, then branches on whether the subject is
     * personal (-> find_matching_memory) or public (-> EXIF + ML Kit clues
     * + specific search built from the visual description). The directive
     * includes concrete BAD/GOOD search-query examples driven by real
     * observed failures (the "ornate European hotel facade" generic miss
     * vs the "Astoria Grand Hotel Oradea Romania" specific hit).
     *
     * The earlier version of this directive forced find_matching_memory
     * as the unconditional first call - which was right for personal
     * photos but wrong for public landmarks (memory is empty by default,
     * and the directive then dead-ended the model). The current
     * vision-first formulation handles both cases by branching on the
     * model's own visual assessment in Step 1.
     *
     * Constraint: only fires when the LATEST user message has an image.
     * If the user is just asking a general "what is X" without a photo,
     * we don't want to push them towards image tools at all.
     *
     * Why we check StateManager directly rather than passing this in: keeps
     * the buildSystemPrompt signature stable, and StateManager.messages is
     * the source of truth for what the user just sent.
     */
    private fun detectImageIdentityIntent(userText: String): String? {
        // First gate: did the user actually attach an image to the
        // current message? If not, this nudge is irrelevant.
        val lastUserMsg = StateManager.messages.value
            .lastOrNull { it.role == baby.bot.app.model.MessageRole.USER && !it.isHiddenFromChat }
        if (lastUserMsg == null || lastUserMsg.images.isEmpty()) return null

        // Second gate: is the user asking an identity-style question?
        // We're permissive here - even a bare "who is this?" or just an
        // image with no text counts (people often just send a photo and
        // expect the bot to know).
        //
        // NOTE: we used to include bare "remember this" here, but that's
        // overwhelmingly a SAVE intent ("please remember this as Onyx"),
        // handled by detectImageSaveIntent instead. The identity-flavoured
        // version is "do you remember" / "remember who", both kept here.
        val text = userText.lowercase().trim()
        val identityPatterns = listOf(
            "who is this", "who's this", "who is that", "who's that",
            "who is it", "who's it", "do you know who",
            "what is this", "what's this", "what is that", "what's that",
            "where is this", "where's this", "where is that", "where's that",
            "do you recognise", "do you recognize",
            "is this ", "is that ",     // "is this Onyx", "is that my car"
            "any idea who", "any idea what", "any idea where",
            "do you remember", "remember who",
            "know who", "know what", "know where",
            "tell me who", "tell me what", "tell me where",
            "tell me about", "tell me ev",    // "tell me everything" + typos
            "tell me anything",
            "describe this", "describe that", "describing",
            "show me what", "explain this", "explain that",
            "info about", "information about",
            "what can you tell", "what do you know"
        )
        // Also fire if the user sent JUST an image with no/very short text
        // - they're implicitly asking "what do you make of this?"
        val isBareImage = text.isEmpty() || text.length < 15
        if (!isBareImage && identityPatterns.none { it in text }) return null

        return "\n\n=== TURN-SPECIFIC: IMAGE ATTACHED — VISION FIRST ===\n" +
            "The user attached an image. Required order of operations for this turn:\n" +
            "\n" +
            "STEP 0 — READ THE AUTO-EXTRACTED CONTEXT at the bottom of the user " +
            "message. It is labelled '[Auto-extracted context for image #N ...]' " +
            "and already contains: GPS coordinates (if the camera recorded any), " +
            "date taken, device, AND visible text + content labels from on-device " +
            "OCR / image labelling. This is FREE information - it is already in " +
            "the message you are reading. DO NOT call get_photo_metadata or " +
            "get_image_clues to re-fetch it; those tools exist as fallback only.\n" +
            "\n" +
            "STEP 1 — LOOK at the image and describe it to yourself (2-4 sentences) " +
            "BEFORE any tool call:\n" +
            "  • Subject type: PERSONAL (user's pet, family, car, room, food they made) " +
            "or PUBLIC (landmark, building, business, product, painting, public space)?\n" +
            "  • Visible text on signs, banners, plaques, storefronts, plates. " +
            "READ STYLIZED AND CURSIVE TEXT TOO — you can do this. Do not skip " +
            "text just because the font is decorative. Hotel names, brand names, " +
            "and landmark plaques are usually in ornate type and they are the " +
            "single most identifying clue an image gives you. Combine your own " +
            "vision with the OCR strings in the auto-context (the on-device OCR " +
            "sometimes catches text you miss and vice versa).\n" +
            "  • Architectural / cultural / regional clues: flags visible, " +
            "language of signage, license plate format, building style " +
            "(Art Nouveau, Secession, Baroque, brutalist, colonial, etc).\n" +
            "  • Distinctive identifiers: proper names visible anywhere, brand " +
            "logos, street names, addresses, monument inscriptions.\n" +
            "\n" +
            "STEP 2 — Choose your path based on Step 1:\n" +
            "  • PERSONAL subject → call find_matching_memory first. " +
            "Scores >=85% answer directly. 60-85% call compare_image. " +
            "<60% or empty: tell the user honestly, optionally offer to save it.\n" +
            "  • PUBLIC subject with GPS in auto-context → name the place " +
            "immediately, then show_map. You do not need to search at all - " +
            "the EXIF coordinates already tell you the location.\n" +
            "  • PUBLIC subject WITHOUT GPS (products, art, animals, " +
            "landmarks identified by visual only) → call " +
            "**find_image_match_online FIRST**, NOT plain search. This is " +
            "important: find_image_match_online runs a search AND does " +
            "perceptual-hash comparison between the user's actual image " +
            "bytes and the web's image bytes. That visual confirmation step " +
            "catches the failure mode where your own vision misreads a logo " +
            "or label and invents a wrong brand name. For example: a " +
            "controller with the '8BitDo' wordmark can look like 'XBADE' " +
            "if you don't read carefully — find_image_match_online compares " +
            "pixels, so it will correctly match 8BitDo product photos and " +
            "you won't ship a hallucinated name to the user. Only fall back " +
            "to plain search if find_image_match_online returns zero matches.\n" +
            "\n" +
            "ANTI-HALLUCINATION RULE (critical for products and brands): if " +
            "you're about to name a specific brand, model number, or proper " +
            "noun based ONLY on what you read off the image, STOP — call " +
            "find_image_match_online first to verify visually. Brand names " +
            "you can't 100% read are the #1 source of confident-but-wrong " +
            "answers. The matcher will either confirm or refute, and either " +
            "outcome is better than a hallucinated label.\n" +
            "\n" +
            "STEP 3 — Build search queries from your VISUAL DESCRIPTION, not from " +
            "generic visual features. This is the single biggest cause of failed " +
            "identification:\n" +
            "  BAD:  'large ornate European hotel building facade' — too generic, " +
            "matches a million stock photos, will not find the actual building.\n" +
            "  BAD:  'castle with red roofs on a hill' — describes a category, " +
            "not an instance.\n" +
            "  GOOD: 'Astoria Grand Hotel Oradea Romania' — if you read 'GRAND " +
            "HOTEL ASTORIA' on the building, use it.\n" +
            "  GOOD: 'Bran Castle Romania' — if architectural + regional clues " +
            "point to a specific named place, name it.\n" +
            "  GOOD: 'Eiffel Tower Paris' — obvious instance identification from " +
            "visual + context.\n" +
            "\n" +
            "STEP 4 — As soon as ANY step gives you a confident identification, " +
            "ANSWER. Do NOT keep chaining tool calls hoping for a stronger signal. " +
            "If after the appropriate path you still can't identify it, say so " +
            "honestly and describe what you DID see — that's still a useful answer.\n" +
            "=== END DIRECTIVE ==="
    }

    /**
     * Fires when the user's latest message has an attached image AND
     * SAVE-style language ("remember this", "save this as X", "this is
     * my Y", "save another photo of Z"). Tells the model to ACTUALLY
     * call the remember_image tool instead of just CLAIMING it saved -
     * the silent-lie bug we hit before this directive existed was the
     * model replying "I've saved this!" without firing any tool.
     */
    private fun detectImageSaveIntent(userText: String): String? {
        // Gate 1: image attached in the latest user message.
        val lastUserMsg = StateManager.messages.value
            .lastOrNull { it.role == baby.bot.app.model.MessageRole.USER && !it.isHiddenFromChat }
        if (lastUserMsg == null || lastUserMsg.images.isEmpty()) return null

        val text = userText.lowercase().trim()
        // Save-intent phrases. Permissive on purpose - false positives
        // here just mean the model gets an extra reminder to use the
        // tool, which is harmless.
        val savePatterns = listOf(
            "remember this", "remember these",
            "save this", "save these",
            "save another", "save more", "save it",
            "another photo of", "more photos of",
            "this is my ",                  // "this is my cat Whiskers"
            "this is ", "these are ",       // declarative naming
            "memorize this", "memorise this",
            "store this", "keep this",
            "add to memory", "add this to memory"
        )
        if (savePatterns.none { it in text }) return null

        // Don't fire if the identity directive would also fire - identity
        // is a question, save is an instruction. The identity check above
        // handles the question case explicitly; we want the save directive
        // only when the user is clearly instructing, not asking.
        val identityCues = listOf("who is", "what is", "who's", "what's", "is this ", "is that ")
        if (identityCues.any { it in text }) return null

        val multipleImages = lastUserMsg.images.size > 1

        return "\n\n=== TURN-SPECIFIC IMAGE SAVE DIRECTIVE ===\n" +
            "The user wants you to SAVE the attached image" +
            (if (multipleImages) "s (${lastUserMsg.images.size} attached)" else "") +
            " to memory. " +
            "You MUST call the appropriate tool - do NOT just reply 'I've saved it' " +
            "without firing a tool. The save only happens via the tool call. " +
            "Replies claiming a save without an actual tool call are a critical " +
            "bug and break the user's trust.\n" +
            "Required steps for this turn:\n" +
            "1. If there's any chance the subject (e.g. 'Onyx', 'my car') already " +
            "exists, call `list_image_memories` FIRST. Use the EXACT existing " +
            "name when you call remember_image - don't invent variants like " +
            "'onyx having snacks' when 'Onyx' already exists. The variant becomes " +
            "the photo_description, not a new subject name.\n" +
            (if (multipleImages)
                "2. Use `remember_images` (plural) to save multiple in one call - " +
                "pass indices for which images to save (skip unwanted ones) and " +
                "names per index (or one name to apply to all).\n"
            else
                "2. Use `remember_image` (singular) to save the photo.\n") +
            "3. ALWAYS include `photo_description` capturing what THIS specific " +
            "shot shows (pose, location, mood) - it's stored alongside the image " +
            "and shown in lists/comparisons later.\n" +
            "4. Only AFTER the tool returns successfully, acknowledge the save " +
            "to the user. If the tool returned an ERROR or DUPLICATE, tell the " +
            "user the truth - don't pretend it worked.\n" +
            "=== END DIRECTIVE ==="
    }

    /**
     * Build the message list to send to the LLM - strips out UI-only tool bubbles.
     * This is THE fix for the "3rd command bug" and the "Gemma calls tool 4x" bug.
     *
     * Also: when a message has llmContentOverride (file attachments), substitute
     * that for the user-visible content so the LLM actually sees the file bodies.
     * Without this, the LLM only sees the chat bubble's clean text like
     * "📎 1 file: foo.py" and not the actual file contents.
     *
     * PLANNER-TRACE COLLAPSE (Bug 3 / £100 burn): every make_plan and
     * update_plan_step call adds TWO hidden <<planner_trace>> SYSTEM messages
     * (the call + its result). On a 9-step task that's 18+ growing messages,
     * ALL re-sent to the model on EVERY round (the 16:56 logcat hit
     * planner_traces=12 by round 10). On cloud backends every one of those
     * tokens is paid for, every round - a big chunk of the burn.
     *
     * They're also pure redundancy: the model only ever needs the CURRENT
     * plan state ("step 3 in progress, 6 remain, next: X"), never the full
     * history of how it got there. So we DROP every planner_trace and, if any
     * existed, append ONE compact, freshly-rebuilt plan-state line from the
     * live StateManager.plan. The model stays fully informed at a fraction of
     * the tokens. (Research bundles are NOT affected - research_topic is a
     * normal Tool, its output rides pendingResults, not planner_traces.)
     */
    // suppressFinalText is true only during the Baby Assist PLANNER phase.
    // It's threaded in solely to suppress the <<work_state>> breadcrumb below
    // (see the plan.isEmpty() branch) - during planning the planner writes
    // exactly one file (the plan .md) with no make_plan, which would otherwise
    // false-trigger the breadcrumb and tell the planner to keep building. All
    // other llmHistory behaviour is identical regardless of this flag.
    private fun llmHistory(suppressFinalText: Boolean = false): List<ChatMessage> {
        val base = StateManager.messages.value
            .filter { !it.isToolBubble }
            .filter { !it.content.startsWith("<<planner_trace>>") }
            // a drawing of this turn: the model has the tool result; the note in bb's own words was copied into answers
            .let { all -> val asked = all.indexOfLast { it.role == MessageRole.USER }; all.filterIndexed { i, m -> i < asked || m.livingScene == null } }
            .map { msg ->
                if (msg.llmContentOverride != null) msg.copy(content = msg.llmContentOverride)
                else msg
            }

        // If there's an active plan, append a single fresh state line. This
        // REPLACES the dropped planner_trace churn with one authoritative
        // "here's exactly where you are" signal, rebuilt every round.
        val plan = StateManager.plan.value
        if (plan.isEmpty()) {
            // No plan exists. Normally we'd return bare history - but if the
            // model has already written files THIS turn (e.g. it skipped
            // make_plan and jumped straight to create_file), bare history is
            // amnesia: across rounds it loses all record of its own actions
            // (tool bubbles are filtered above, pendingResults only carries the
            // last round). By round 2 it summarizes and quits. This breadcrumb
            // is the no-plan analog of <<plan_state>>: it gives the model back
            // a record of what it has built this turn plus a nudge to either
            // keep going or plan properly. writtenFiles() is turn-scoped
            // (cleared per turn, re-seeded on resume), so this is never stale.
            val noPlanWritten = StateManager.writtenFiles()
            if (noPlanWritten.isEmpty()) {
                // Planner phase (suppressFinalText) with nothing written yet:
                // the planner has typically just done research and now needs to
                // WRITE THE PLAN FILE. Returning bare history here gives it no
                // push to do that - and intermittently the planner emits an
                // empty round and stops, leaving NO plan file (the
                // EMPTY_TEXT_FALLBACK + "could not read plan file" failure).
                // Give it the planner analog of the <<work_state>> breadcrumb:
                // a nudge that its next action is create_file for the plan. The
                // exact filename + format are already in the planner system
                // prompt; this just breaks the post-research stall. Only fires
                // in planner phase (suppressFinalText); the normal single-model
                // path returns bare history exactly as before.
                if (suppressFinalText) {
                    return base + ChatMessage(
                        role = MessageRole.SYSTEM,
                        content = "<<planner_nudge>> You are PLANNING. If you have gathered what you need (or have enough to proceed), your NEXT action MUST be to call create_file to write the plan to the plans/ folder using the exact filename from your instructions. Do not reply with prose and do not stop without writing the plan file - the worker has nothing to build until the plan file exists. Write it now.",
                        isHiddenFromChat = true
                    )
                }
                return base
            }
            // Baby Assist PLANNER phase (suppressFinalText): the planner's job
            // is research -> write the ONE plan .md -> STOP. It has no make_plan
            // tool-plan (plan.isEmpty()==true) and it just wrote a file, so the
            // breadcrumb below would FALSE-fire and tell the planner to keep
            // building - which makes it do the worker's job. Suppress it here;
            // bare history lets the planner stop after the plan file. The
            // normal single-backend case (suppressFinalText=false) is unchanged.
            if (suppressFinalText) return base
            val noPlanLine = buildString {
                append("<<work_state>> No plan was made, but you have already ")
                append("created these files THIS turn (they EXIST on disk - do ")
                append("NOT re-create or re-write them):\n")
                noPlanWritten.forEach { p -> append("  - "); append(p); append('\n') }
                append("The task is likely NOT complete. Either continue ")
                append("building the remaining files with create_file, or call ")
                append("make_plan now to organize the rest. Do NOT write a ")
                append("summary or describe remaining work as prose - keep ")
                append("using tools until the task is actually finished.")
            }
            return base + ChatMessage(
                role = MessageRole.SYSTEM,
                content = noPlanLine,
                isHiddenFromChat = true
            )
        }

        val done = plan.count { it.status == baby.bot.app.model.PlanStepStatus.DONE }
        val remaining = plan.count {
            it.status == baby.bot.app.model.PlanStepStatus.PENDING ||
            it.status == baby.bot.app.model.PlanStepStatus.IN_PROGRESS
        }
        val inProgress = plan.firstOrNull {
            it.status == baby.bot.app.model.PlanStepStatus.IN_PROGRESS
        }
        val nextStep = inProgress ?: plan.firstOrNull {
            it.status == baby.bot.app.model.PlanStepStatus.PENDING
        }
        val nextIdx = if (nextStep != null) plan.indexOf(nextStep) + 1 else 0

        val written = StateManager.writtenFiles()

        val stateLine = buildString {
            append("<<plan_state>> ")
            append(done); append('/'); append(plan.size); append(" steps done")
            if (remaining > 0) { append(", "); append(remaining); append(" remaining") }
            append(".\n")
            plan.forEachIndexed { idx, step ->
                append(idx + 1); append(". ["); append(step.status.name)
                append("] "); append(step.text); append('\n')
            }
            // Files-already-written listing + re-read/re-create suppression.
            //
            // Two failure modes this kills:
            //  1. Re-READING: the model burns rounds calling read_file on files
            //     it already created "to verify" - wasted ~6 rounds on a 12-step
            //     build and pushed the last file past MAX_TOOL_ROUNDS.
            //  2. Re-CREATING (the Continue-resume duplication): a segment ends
            //     right after create_file but before update_plan_step, so on
            //     resume the step looks not-DONE and the model rewrites the file
            //     from scratch - often with a DIFFERENT folder layout
            //     ("style.css" vs "css/style.css"). create_file overwrites by
            //     name, so the project ends up internally inconsistent.
            //
            // Listing the exact paths gives the model ground truth: "these
            // already exist, don't touch them." If the next step's file is
            // already in the list, it should mark the step done and move on.
            if (written.isNotEmpty()) {
                append("FILES ALREADY CREATED this turn (these EXIST on disk - do ")
                append("NOT re-create, re-write, or read_file them):\n")
                written.forEach { p -> append("  - "); append(p); append('\n') }
                append("If the next step's file is already in this list, just ")
                append("mark that step done with update_plan_step and move on - ")
                append("do NOT write it again (a second create_file with a ")
                append("different path/layout breaks the project).\n")
            } else {
                append("Any file you create IS saved on disk the moment ")
                append("create_file returns success. Do NOT read_file to ")
                append("re-verify files you just wrote; trust the success and ")
                append("move on.\n")
            }
            if (nextStep != null) {
                append("NEXT ACTION (do this immediately, nothing else first): ")
                append("perform step ").append(nextIdx).append(" (\"")
                append(nextStep.text).append("\") with the appropriate action ")
                append("tool, then update_plan_step to mark it done. ")
                append("The step text above IS your full instruction - you ")
                append("already know the task, so do NOT read Instructions.md ")
                append("again, do NOT call list_files to re-check, and do NOT ")
                append("call make_plan (the plan already exists). Act on the step now.")
            } else {
                append("All steps complete - send your final reply to the user now. ")
                append("Do NOT call any more tools.")
            }
        }
        return base + ChatMessage(
            role = MessageRole.SYSTEM,
            content = stateLine,
            isHiddenFromChat = true
        )
    }

    private suspend fun runWithTools(
        ctx: Context,
        client: LlmClient,
        backend: LlmBackend,
        systemPrompt: String,
        userText: String,
        tools: List<Tool>,
        // When true, the assistant's final text is NOT committed to the
        // chat history and is NOT spoken via TTS. Used by Baby Assist
        // for the planner phase: the planner's tool calls (e.g. writing
        // plan.md) still appear in chat as normal file chips, but the
        // planner's internal narration ("Okay, I'll write a plan...")
        // stays out of the user's view. Memory extraction is also
        // skipped because the planner's text isn't actual dialogue.
        suppressFinalText: Boolean = false,
        // True when this run was entered via continueLastRun (the user tapped
        // Continue). Enables the re-create GATE: a create_file targeting a path
        // already written THIS TURN is refused, because the only situation that
        // produces such a call is a resume re-doing a step whose file the prior
        // segment already wrote (the boundary landed after create_file but
        // before update_plan_step). On a normal in-budget run this is false, so
        // the model keeps full freedom to legitimately rewrite a file it's
        // iterating on.
        isResume: Boolean = false
    ) {
        var pendingResults: List<ToolResult> = emptyList()
        val accumulatedResponse = StringBuilder()

        // TURN-WIDE TOOL HISTORY (Nov 2026). pendingResults above is still
        // the LAST round only (EMPTY_TEXT_FALLBACK etc. read it), but what
        // the model is SHOWN each round is now every tool call + result of
        // this turn, in order, round-tagged (see replayHistory()).
        //
        // Before: each round replaced the previous one's results, so from
        // round 2 on the model couldn't see what it had already done. That
        // was the root of every "it keeps doing the same thing" loop - it
        // re-called location+weather, re-searched the same grass asset 4
        // times, and after a render guard said STOP it re-tried edit_drawing
        // ~30 rounds running (gpt-6.2-astra, 21 Nov): each round looked to
        // it like the first refusal. The research/plan hidden-SYSTEM
        // persistence further down patched this for two tool families only;
        // this fixes it for all tools on all backends.
        val turnToolHistory = mutableListOf<ToolResult>()

        // Safety brake. Rounds in a row where the model called tools but
        // every call was refused by a guard (duplicate, render cap, gates)
        // and nothing actually ran. With full history the model should now
        // see its refusals and stop on its own; this is the backstop.
        var consecutiveRefusedRounds = 0
        var refusalBrakeTripped = false

        // Tracks every (toolName + args) signature we've already executed in THIS user turn.
        // Prevents the model from re-calling the same tool round after round - which Gemma 4
        // tends to do when it sees its own tool result in the conversation history.
        val executedSignatures = mutableSetOf<String>()

        // Build-research gate: track whether the user's request requires
        // grounded research and whether the model has actually done it yet.
        // The flag flips when web_fetch has been called this turn. Until
        // then, create_file calls are blocked with a corrective error.
        // Without this gate, the model tends to: do one quick web_search,
        // see teasers, then jump straight to create_file with generic
        // training-data content - exactly what the user asked us NOT to do
        // when they said "use the search to help" or "based on what you find".
        val requiresResearch = needsResearchGrounding(userText)
        var hasFetched = false

        // Research-spend brake (Bug 2 / £100 burn). Counts how many
        // research-bearing tool calls (search / research_topic / web_fetch)
        // have actually run this turn. Each one is a real multi-query fetch
        // that costs real money on cloud backends - the 16:56 logcat showed
        // the model calling research_topic 6 times in 11 rounds, re-running
        // near-identical Prince-of-Persia searches, while make_plan looped
        // alongside it. With the full context re-sent every round, that's
        // how a single multi-file task vaporised £100 in an hour.
        //
        // After MAX_RESEARCH_CALLS, all three research tools are HARD-blocked
        // with a corrective error telling the model it has enough material and
        // must now produce its files / answer. This caps the spend even if the
        // model completely ignores the plan and keeps trying to research.
        var researchCallCount = 0

        // Planner enforcement state: tracks whether the model successfully
        // ran a state-changing action tool (open_app, tap, type_text, etc.)
        // since the last update_plan_step call.
        //
        // When true, the next state-changing action is BLOCKED with a
        // corrective error telling the model to call update_plan_step
        // first. Forces compliance with the "update after every action"
        // rule that the prompt alone wasn't strong enough to enforce - the
        // log showed the model would call update_plan_step ONCE in 19 rounds.
        //
        // Only relevant when there's an active plan; gate is bypassed when
        // plan is empty (turns where the planner isn't being used).
        //
        // read_screen is exempt - it's pure observation, doesn't change
        // state, doesn't progress a plan step on its own. The model can
        // (and should) read_screen multiple times between actions to
        // verify the screen state.
        var actionPendingUpdate = false
        // Name of the last action that left the update flag set, so the
        // refusal message can refer to it specifically. Empty when no
        // pending update.
        var lastActionName = ""

        // Premature-termination nudge (Bug from 04:47 logcat). The model
        // sometimes emits a sentence like "Now the CSS and all the JS
        // modules." and ENDS the turn with 6 steps still pending - it
        // announced the remaining work then stopped instead of doing it.
        // When that happens we inject ONE corrective nudge and let it
        // continue. ONE-SHOT only (this flag) so it can never become a
        // loop: if it stops a second time, we let the turn end.
        var nudgedOnPendingSteps = false

        for (round in 0 until MAX_TOOL_ROUNDS) {
            val builder = StringBuilder()
            var firstToken = true
            var toolCalls: List<baby.bot.app.tools.ToolCall>? = null

            // Re-read the clean LLM history each round (without tool bubbles).
            // Pass suppressFinalText so the planner phase (Baby Assist) skips
            // the work_state breadcrumb that would otherwise tell it to keep
            // building after writing its plan file.
            val cleanHistory = llmHistory(suppressFinalText)

            // Diagnostic: round-level summary of what the model is about to see.
            // Counts roles and flags so we can spot history-shape problems
            // (e.g. too many hidden planner messages drowning out user msg,
            // or hidden assistant messages persisting after the SYSTEM-role fix).
            val byRole = cleanHistory.groupingBy { it.role }.eachCount()
            val hiddenInHistory = cleanHistory.count { it.isHiddenFromChat }
            val plannerTraceCount = cleanHistory.count { it.content.startsWith("<<planner_trace>>") }
            val replay = replayHistory(turnToolHistory)
            val showsPicture = replay.any { it.pictures.isNotEmpty() }
            var pictureRefused = false
            Log.d(TAG, "ROUND_START round=$round history_size=${cleanHistory.size} " +
                "by_role=$byRole hidden=$hiddenInHistory planner_traces=$plannerTraceCount " +
                "pending_results=${pendingResults.size} turn_tool_history=${replay.size}")

            client.chatStream(
                backend = backend,
                messages = cleanHistory,
                systemPrompt = systemPrompt,
                tools = tools,
                toolResults = replay
            )
                .catch { e ->
                    // Log loudly so we can distinguish network/parse errors
                    // from the "model silently returned nothing" case. Both
                    // currently end at TURN_END with raw_text_len=0, but
                    // they have very different root causes:
                    //   - This log fires => stream layer threw (DNS, socket
                    //     reset, malformed response, JSON parse fail).
                    //   - This log absent + raw_text_len=0 => model decided
                    //     to send zero tokens. Different problem entirely.
                    Log.w(TAG, "STREAM_CATCH round=$round exception=${e.javaClass.simpleName} message='${e.message}'")
                    emitError(ctx, e.message ?: "Unknown error")
                }
                .collect { chunk ->
                    when (chunk) {
                        is ChatChunk.Token -> {
                            if (firstToken) {
                                StateManager.setState(BabyBotState.RESPONDING)
                                firstToken = false
                            }
                            builder.append(chunk.text)
                            StateManager.appendStreamingText(chunk.text)
                        }
                        is ChatChunk.ToolCalls -> {
                            toolCalls = chunk.calls
                        }
                        is ChatChunk.Image -> {
                            // Nano Banana Pro / Gemini 3 Image-class models
                            // return generated images as inline_data parts
                            // in the chat response stream (NOT as tool
                            // calls). Surface them immediately as a fresh
                            // ASSISTANT message so they appear in the UI;
                            // text content keeps streaming into the
                            // builder separately.
                            StateManager.addMessage(
                                ctx,
                                ChatMessage(
                                    role = MessageRole.ASSISTANT,
                                    content = "",
                                    images = listOf(chunk.b64)
                                )
                            )
                        }
                        is ChatChunk.Done -> { /* handled below */ }
                        is ChatChunk.Error -> {
                            if (showsPicture && firstToken && ModelEyes.refusedPicture(chunk.message)) {
                                Log.w(TAG, "PICTURE_REFUSED round=$round '${chunk.message.take(160)}'")
                                pictureRefused = true
                                return@collect
                            }
                            emitError(ctx, chunk.message)
                            return@collect
                        }
                    }
                }

            // The model turned out not to take pictures: the same round again
            // without them, so the user still gets their answer.
            if (pictureRefused) {
                ModelEyes.blind(backend)
                for (i in turnToolHistory.indices) turnToolHistory[i] = turnToolHistory[i].copy(pictures = emptyList())
                continue
            }

            if (builder.isNotEmpty()) {
                if (accumulatedResponse.isNotEmpty()) accumulatedResponse.append("\n\n")
                accumulatedResponse.append(builder)
            }

            // Recovery for weak-tool-calling models (Qwen 2.5 Coder, older
            // Gemmas, Phi-3, Mistral 7B, etc): some models "narrate" tool
            // calls by printing them as JSON code blocks instead of properly
            // emitting them through the function-call mechanism. If the
            // server gave us no real tool_calls but the streamed text
            // contains a fenced JSON block whose 'name' matches a registered
            // tool, treat that as if it had been a proper tool call.
            //
            // This also catches the dangerous "I'll set the volume to 100"
            // hallucination - where the model claims a tool ran but never
            // actually called it. Now we'll detect the JSON block, REALLY
            // call the tool, and the model gets to react to the actual
            // result on the next round.
            var calls = toolCalls
            if (calls.isNullOrEmpty() && builder.isNotEmpty()) {
                val recovered = extractFencedToolCalls(builder.toString())
                if (recovered.isNotEmpty()) {
                    Log.w(TAG, "RECOVERED ${recovered.size} fenced tool call(s) from text - " +
                            "model didn't emit them properly. Names: ${recovered.map { it.name }}")
                    calls = recovered
                    // Strip the fenced blocks from accumulatedResponse so they
                    // don't appear in the final user-facing message. The user
                    // will see the executed tool bubbles and the model's next
                    // response instead - cleaner than showing both.
                    val stripped = stripFencedJsonBlocks(accumulatedResponse.toString())
                    accumulatedResponse.clear()
                    accumulatedResponse.append(stripped)
                }
            }

            if (calls.isNullOrEmpty()) {
                // Done. Parse out mood tag, strip it from the display text.
                val rawText = accumulatedResponse.toString()
                val planSnapshot = StateManager.plan.value
                val pendingSteps = planSnapshot.count {
                    it.status == baby.bot.app.model.PlanStepStatus.PENDING ||
                    it.status == baby.bot.app.model.PlanStepStatus.IN_PROGRESS
                }
                Log.d(TAG, "TURN_END round=$round reason=no_tool_calls " +
                    "raw_text_len=${rawText.length} plan_pending_steps=$pendingSteps " +
                    "raw_text_preview='${rawText.take(150).replace("\n", " ⏎ ")}'")

                // One-shot continuation nudge. If the model tried to end the
                // turn but the plan still has pending/in-progress steps, it
                // probably announced remaining work and stopped (the 04:47
                // failure). Push it once to actually continue. Guarded by
                // nudgedOnPendingSteps so this can fire AT MOST ONCE per turn -
                // a second stop is honoured, so we never loop here.
                if (pendingSteps > 0 && !nudgedOnPendingSteps && !suppressFinalText) {
                    nudgedOnPendingSteps = true
                    val nextStep = planSnapshot.firstOrNull {
                        it.status == baby.bot.app.model.PlanStepStatus.IN_PROGRESS
                    } ?: planSnapshot.firstOrNull {
                        it.status == baby.bot.app.model.PlanStepStatus.PENDING
                    }
                    val nextIdx = if (nextStep != null) planSnapshot.indexOf(nextStep) + 1 else 0
                    Log.d(TAG, "PENDING_STEPS_NUDGE round=$round pending=$pendingSteps nextIdx=$nextIdx")
                    val nudge = buildString {
                        append("You stopped, but the plan is NOT finished - ")
                        append(pendingSteps).append(" step(s) still remain. ")
                        append("Do NOT end your turn yet. ")
                        if (nextStep != null) {
                            append("Continue NOW with step ").append(nextIdx)
                            append(" (\"").append(nextStep.text).append("\"): ")
                            append("call the appropriate tool (create_file / ")
                            append("create_directory / etc.), then update_plan_step. ")
                        }
                        append("Keep going until every step is DONE. Only then reply to the user.")
                    }
                    // Feed the nudge back as a synthetic tool-result so the
                    // next round sees it in pendingResults, exactly like a
                    // real corrective. Reuse a plan tool name so the backends
                    // that key results to prior tool_calls stay consistent.
                    val nudgeResult = ToolResult(
                        id = "nudge_${System.currentTimeMillis()}",
                        name = "update_plan_step",
                        output = nudge,
                        isError = true,
                        originatingCall = null,
                        round = round
                    )
                    pendingResults = listOf(nudgeResult)
                    // Call-less corrective: every client now replays these
                    // as plain user text (they used to be dropped by the
                    // OpenAI path and miscounted by Gemini).
                    turnToolHistory.add(nudgeResult)
                    StateManager.clearStreamingText()
                    StateManager.setState(BabyBotState.THINKING)
                    continue
                }
                // Defense-in-depth: some models (notably certain Gemma 4
                // and GPT-OSS quants on Ollama) leak reasoning-channel
                // tokens like "<|channel>thought" / "<channel|>" or
                // <think>...</think> blocks into the final assistant text.
                // Strip them BEFORE extractMoodTag so mood detection sees
                // the same clean text the user will.
                val stripped = stripReasoningMarkerLeaks(rawText)
                val (cleanText, parsedMood) = extractMoodTag(stripped)

                // Update mood flow (eyes will animate to the new expression)
                StateManager.setMood(parsedMood ?: baby.bot.app.model.Mood.NEUTRAL)

                if (cleanText.isNotEmpty()) {
                    // Diagnostic log: assistant text reply landed in chat.
                    // Watch for content starting with [planner], <<planner_trace>>,
                    // or other internal-looking strings - that means the model
                    // is echoing hidden context as its own dialogue.
                    val preview = cleanText.take(120).replace("\n", " ⏎ ")
                    val looksLikePlannerEcho =
                        cleanText.contains("[planner]") ||
                        cleanText.contains("<<planner_trace>>") ||
                        cleanText.contains("update_plan_step(") ||
                        cleanText.startsWith("[") && cleanText.contains("called")
                    Log.d(TAG, "ASSISTANT_TEXT_REPLY length=${cleanText.length} echo_suspect=$looksLikePlannerEcho preview='$preview' suppressed=$suppressFinalText")

                    if (!suppressFinalText) {
                        StateManager.addMessage(
                            ctx,
                            ChatMessage(role = MessageRole.ASSISTANT, content = cleanText)
                        )
                        // Speak it out loud (no mood tag gets spoken - nice!)
                        TtsManager.speak(cleanText)

                        val convId = StateManager.activeConversationId.value
                        if (convId != null) {
                            MemoryManager.extractFromTurn(
                                ctx = ctx,
                                backend = backend,
                                conversationId = convId,
                                recentUserMessage = userText,
                                recentAssistantResponse = cleanText
                            )
                        }
                    }
                } else {
                    // Empty-text fallback. The model returned nothing - no
                    // tool calls AND no text reply. This usually happens when:
                    //
                    //   (a) the network request failed mid-stream (OkHttp
                    //       throws, ChatChunk.Error fires, emitError adds a
                    //       generic "Error: <message>" to chat - but the
                    //       message can be misleading like "Unable to resolve
                    //       host" when the actual issue is something else),
                    //   (b) the model produced an empty response after seeing
                    //       a confusing tool result and didn't know what to
                    //       say.
                    //
                    // For (b) specifically, the last tool result often
                    // contains a perfectly-good user-directed message we can
                    // surface instead of leaving the user staring at silence
                    // (or a misleading network error from path (a)).
                    //
                    // The accessibility-disabled error is the canonical case:
                    // the tool already says "Tell the user to go to Settings",
                    // so we just... tell the user. Not all tool results are
                    // suitable - generic "Tapped X" or screen dumps would be
                    // weird as user replies. We only surface results whose
                    // text starts with a clear user-directed instruction.
                    val lastResult = pendingResults.lastOrNull()
                    val fallback = userFacingFallback(lastResult)
                    if (fallback != null) {
                        Log.d(TAG, "EMPTY_TEXT_FALLBACK using last tool result name=${lastResult?.name} preview='${fallback.take(100).replace("\n", " ⏎ ")}'")
                        StateManager.addMessage(
                            ctx,
                            ChatMessage(role = MessageRole.ASSISTANT, content = fallback)
                        )
                        TtsManager.speak(fallback)
                    } else {
                        Log.d(TAG, "EMPTY_TEXT_FALLBACK no usable last-tool-result; staying silent")
                    }
                }
                StateManager.clearStreamingText()
                StateManager.setState(BabyBotState.IDLE)
                OllamaLifecycleManager.markActivity()
                return
            }

            // Execute tools. Each call produces a tool bubble pair (invocation + result)
            // that is shown to the user but flagged isToolBubble=true so it's filtered
            // from future LLM history.
            StateManager.setState(BabyBotState.EXECUTING)
            StateManager.clearStreamingText()

            // Deduplicate tool calls within this round - some models emit the same tool twice
            val seenThisRound = mutableSetOf<String>()
            val uniqueCalls = calls.filter { call ->
                val sig = "${call.name}:${call.arguments}"
                seenThisRound.add(sig)
            }

            val results = mutableListOf<ToolResult>()
            // Calls that genuinely executed this round (reached the
            // TOOL_CALL log below). Anything in `results` NOT in here was
            // refused by a guard - used for TOOL_REFUSED logging and the
            // refusal brake after the loop.
            val executedCallIds = mutableSetOf<String>()
            for (call in uniqueCalls) {
                val sig = "${call.name}:${call.arguments}"

                // make_plan HARD GATE (Bug 1 / £100 burn). The PlanTools
                // make_plan "STOP. A plan already exists" guard returns a
                // plain string -> the framework wraps it isError=FALSE -> the
                // model reads it as a SUCCESS and happily ignores the word
                // "STOP", re-calling make_plan and research_topic on a loop
                // (the 16:56 logcat: make_plan at rounds 0,2,4,6,9 + a
                // research_topic between each, never advancing a step). Text
                // alone never stops a model; only a refused tool does.
                //
                // So we block it HERE, mechanically, the same way the
                // create_file research gate works: if a live plan already
                // exists, make_plan is refused with isError=true (the model's
                // own framework now flags it as a failed call) and we hand
                // back the current plan state + the literal next step. The
                // model cannot re-plan no matter how many times it tries.
                run {
                    if (call.name != "make_plan") return@run
                    val plan = StateManager.plan.value
                    val hasLiveSteps = plan.any {
                        it.status == baby.bot.app.model.PlanStepStatus.PENDING ||
                        it.status == baby.bot.app.model.PlanStepStatus.IN_PROGRESS
                    }
                    if (!hasLiveSteps) return@run  // first plan of the turn - allow it through
                    val inProgress = plan.firstOrNull {
                        it.status == baby.bot.app.model.PlanStepStatus.IN_PROGRESS
                    }
                    val nextStep = inProgress ?: plan.firstOrNull {
                        it.status == baby.bot.app.model.PlanStepStatus.PENDING
                    }
                    val nextIdx = plan.indexOf(nextStep) + 1
                    val refusalText = buildString {
                        append("BLOCKED: make_plan was REFUSED. A plan already exists ")
                        append("for this turn and you may not create another one. ")
                        append("Re-planning is forbidden - it wastes money and makes ")
                        append("no progress. EXECUTE the plan you already have.\n\n")
                        append("Current plan:\n")
                        plan.forEachIndexed { idx, step ->
                            append(idx + 1); append(". ["); append(step.status.name)
                            append("] "); append(step.text); append('\n')
                        }
                        if (nextStep != null) {
                            append("\nYour NEXT action: do step ").append(nextIdx)
                            append(" (\"").append(nextStep.text).append("\") using a ")
                            append("REAL tool (create_file, create_directory, etc.), ")
                            append("then call update_plan_step to mark it done. ")
                            append("Do NOT call make_plan, search, or research_topic again.")
                        }
                    }
                    results.add(ToolResult(
                        id = call.id,
                        name = call.name,
                        output = refusalText,
                        isError = true,
                        originatingCall = call
                    ))
                }
                // If the make_plan gate above added a refusal, skip executing
                // this call. (We can't `continue` from inside the run{} lambda,
                // so detect the just-added refusal here.)
                if (call.name == "make_plan" &&
                    results.lastOrNull()?.originatingCall === call &&
                    results.last().isError) {
                    Log.d(TAG, "MAKE_PLAN_BLOCKED round=$round - live plan exists, refused re-plan")
                    continue
                }

                // Re-read TOKEN GUARD (cloud-model spend). The model has a
                // habit of re-reading files it ALREADY wrote this turn before
                // moving to the next plan step - sometimes several large files
                // in a single round. Their contents are already in the model's
                // conversation history, so re-reading re-feeds tens of KB back
                // into context for zero new information, which costs real money
                // on a paid cloud backend. If read_file targets a path already
                // in writtenFiles(), short-circuit with a SOFT stub: keep the
                // header (so the model still knows the file exists and its
                // size) but drop the body and tell it to use its history and
                // continue. Soft (isError=false) because re-reading isn't a
                // failure, just waste - we don't want the model to think
                // something broke. Only fires for files THIS turn wrote, so a
                // legitimate read of a pre-existing/user file passes through.
                if (call.name == "read_file") {
                    val readPath = if (call.arguments.has("filename") &&
                        !call.arguments.get("filename").isJsonNull)
                        call.arguments.get("filename").asString.trim().trim('/')
                    else ""
                    if (readPath.isNotEmpty() && readPath in StateManager.writtenFiles()) {
                        Log.d(TAG, "READ_FILE_STUBBED round=$round path=$readPath - already written this turn")
                        results.add(ToolResult(
                            id = call.id,
                            name = call.name,
                            output = "=== $readPath (already created this turn) ===\n" +
                                "You ALREADY wrote this file earlier this turn - its full " +
                                "contents are in your conversation history above. Do NOT " +
                                "re-read files you created; it wastes tokens and tells you " +
                                "nothing new. If you need to change it, call edit_file " +
                                "directly. Otherwise continue with your next plan step now.",
                            isError = false,
                            originatingCall = call
                        ))
                        continue
                    }
                }

                // Research-spend HARD GATE (Bug 2 / £100 burn). Once the model
                // has used its research budget, refuse further search /
                // research_topic / web_fetch calls. This is the spend ceiling:
                // even if every other guard fails, the model physically cannot
                // run more paid fetches than MAX_RESEARCH_CALLS this turn.
                if (call.name in setOf("search", "research_topic", "web_fetch") &&
                    researchCallCount >= MAX_RESEARCH_CALLS) {
                    Log.d(TAG, "RESEARCH_CAP_BLOCKED round=$round name=${call.name} count=$researchCallCount/$MAX_RESEARCH_CALLS")
                    results.add(ToolResult(
                        id = call.id,
                        name = call.name,
                        output = "BLOCKED: you have already run $researchCallCount research " +
                            "calls this turn (the limit is $MAX_RESEARCH_CALLS). You have " +
                            "MORE than enough material in the research bundles already in " +
                            "this conversation. Re-searching the same topic wastes money and " +
                            "tells you nothing new. STOP researching. Use what you have to " +
                            "produce your deliverables NOW (create_file / create_directory), " +
                            "then give the user your final reply. Further search / " +
                            "research_topic / web_fetch calls this turn will be refused.",
                        isError = true,
                        originatingCall = call
                    ))
                    continue
                }

                // Build-research gate: block premature create_file when the
                // user asked for research-grounded output but the model
                // hasn't actually fetched any source content yet. Returns
                // a corrective error that tells the model exactly what to
                // do instead, so it loops back into a web_fetch on the
                // next round rather than just giving up.
                if (requiresResearch && !hasFetched && call.name == "create_file") {
                    val refusalResult = ToolResult(
                        id = call.id,
                        name = call.name,
                        output = "BLOCKED: The user asked you to use search results / fetched " +
                            "content to inform what you build, but you haven't called any " +
                            "research-bearing tool yet this turn. You must:\n" +
                            "  1. Call `search` (with appropriate type and depth) to research " +
                            "the topic. The tool auto-fetches the top sources for you, so the " +
                            "digest you get back IS the actual page content - not snippets.\n" +
                            "  2. (Or use `research_topic` if the task needs decomposition into " +
                            "multiple sub-questions.)\n" +
                            "  3. Read the digest content - patterns, code, data, structure.\n" +
                            "  4. THEN call create_file with output that actually USES what you " +
                            "researched (not generic training-data patterns).\n" +
                            "Do this NOW. After at least one search/research_topic/web_fetch " +
                            "this turn, create_file calls will be allowed.",
                        isError = true,
                        originatingCall = call
                    )
                    results.add(refusalResult)
                    continue
                }

                // Re-create HARD GATE (Continue-resume duplication fix).
                //
                // On a resume, the model's first move is almost always to
                // re-do the step whose file the PREVIOUS segment already wrote
                // (the round budget ran out after create_file but before
                // update_plan_step, so the step still looks IN_PROGRESS). The
                // plan_state "FILES ALREADY CREATED" listing + the continue
                // instruction ask it not to - but the logcat shows the model
                // ignoring that and rewriting the file from scratch, often with
                // a DIFFERENT folder layout / engine, breaking the project
                // (create_file overwrites by name).
                //
                // So we block it MECHANICALLY, exactly like make_plan: if this
                // is a resume AND the target path was already written this turn,
                // refuse with isError=true and tell the model to mark the step
                // done and move on. Keyed on PATH MEMBERSHIP, not round number,
                // so genuinely-new files written later in the same resume
                // segment (not yet in the set) pass through untouched. Gated on
                // isResume so normal in-budget runs keep full freedom to rewrite
                // a file they're iterating on.
                if (isResume && call.name == "create_file") {
                    val candidatePath = createFilePath(call.arguments)
                    if (candidatePath != null && candidatePath in StateManager.writtenFiles()) {
                        val plan = StateManager.plan.value
                        val inProgress = plan.firstOrNull {
                            it.status == baby.bot.app.model.PlanStepStatus.IN_PROGRESS
                        }
                        val nextStep = inProgress ?: plan.firstOrNull {
                            it.status == baby.bot.app.model.PlanStepStatus.PENDING
                        }
                        val nextIdx = if (nextStep != null) plan.indexOf(nextStep) + 1 else 0
                        val refusalText = buildString {
                            append("BLOCKED: create_file was REFUSED. The file \"")
                            append(candidatePath)
                            append("\" was ALREADY created earlier this turn and exists on ")
                            append("disk - re-creating it would overwrite good work with a ")
                            append("different version and break the project. Do NOT write it ")
                            append("again.\n")
                            if (inProgress != null) {
                                // The blocked file most likely corresponds to the
                                // current IN_PROGRESS step. Tell the model to close
                                // it out and advance.
                                append("If this was the file for the current step, mark ")
                                append("that step DONE with update_plan_step now. ")
                            }
                            if (nextStep != null) {
                                append("Then continue with step ").append(nextIdx)
                                append(" (\"").append(nextStep.text).append("\") - a ")
                                append("DIFFERENT, not-yet-created file. ")
                            }
                            append("Do NOT call create_file for any path already created ")
                            append("this turn.")
                        }
                        results.add(ToolResult(
                            id = call.id,
                            name = call.name,
                            output = refusalText,
                            isError = true,
                            originatingCall = call
                        ))
                        Log.d(TAG, "RECREATE_BLOCKED round=$round path=$candidatePath - already written this turn (resume)")
                        continue
                    }
                }
                // run a state-changing action (tap, type_text, open_app, etc.)
                // and there's an active plan, it MUST call update_plan_step
                // before any other state-changing action. Without this, the
                // log showed update_plan_step getting called once in 19 rounds
                // while actions piled up.
                //
                // Bypass conditions (NOT a state-changing action):
                //   - the call IS update_plan_step (this is what we want)
                //   - read_screen / scroll - observation/passive
                //   - search / research_topic / web_fetch - external info,
                //     not a UI action that progresses a plan step
                //   - any tool that's not in the action set (sensors, info
                //     tools, etc.) - they don't progress plans either
                //   - no active plan (planner isn't being used this turn)
                val planActionTools = setOf(
                    "open_app",
                    "set_alarm", "set_timer", "navigate_to", "make_call",
                    "send_sms", "send_email", "control_volume", "create_file", "edit_file",
                    "delete_file", "set_clipboard", "take_photo"
                )
                val planIsActive = StateManager.plan.value.isNotEmpty()
                if (planIsActive && actionPendingUpdate && call.name in planActionTools) {
                    val plan = StateManager.plan.value
                    val nextPending = plan.firstOrNull {
                        it.status == baby.bot.app.model.PlanStepStatus.IN_PROGRESS
                    } ?: plan.firstOrNull {
                        it.status == baby.bot.app.model.PlanStepStatus.PENDING
                    }
                    val nextIdx = plan.indexOf(nextPending) + 1
                    val refusalText = buildString {
                        append("BLOCKED. You completed `$lastActionName` but didn't ")
                        append("update the plan. Call update_plan_step FIRST.\n\n")
                        append("Current plan:\n")
                        plan.forEachIndexed { idx, step ->
                            append(idx + 1)
                            append(". [")
                            append(step.status.name)
                            append("] ")
                            append(step.text)
                            append('\n')
                        }
                        if (nextPending != null) {
                            append("\nMark step $nextIdx done if `$lastActionName` ")
                            append("completed it (\"${nextPending.text}\"). ")
                            append("Then proceed with the next step. ")
                            append("If `$lastActionName` did NOT complete that step, ")
                            append("mark it failed and continue with the rest of the plan.")
                        }
                    }
                    val refusalResult = ToolResult(
                        id = call.id,
                        name = call.name,
                        output = refusalText,
                        isError = true,
                        originatingCall = call
                    )
                    results.add(refusalResult)
                    continue
                }
                // Emergency brake: if the model already called this exact tool with
                // identical args earlier in this turn, refuse to run it again.
                // Gemma 4 tends to re-call navigate_to, set_timer, etc. after seeing
                // its own tool result. This stops the loop dead.
                //
                // EXCEPTION: tools that read live state or whose result depends
                // on current screen/world are inherently repeatable. read_screen
                // returns different content as the user navigates; web_fetch on
                // the same URL might be called twice with different max_chars to
                // drill in further; recall_search should be re-callable for
                // different cached queries; sensors return new readings. Dedup
                // is meant for stateful one-shot actions like set_timer(60), not
                // for inspect/read tools.
                val isRepeatableTool = call.name in setOf(
                    "get_clipboard", "get_battery_level", "get_current_time",
                    "get_current_location", "get_weather",
                    "search", "research_topic",
                    "web_fetch", "recall_search", "control_volume",
                    // Planner: update_plan_step is called once per step in
                    // multi-step tasks. Each call has different step+status
                    // args so signature dedup wouldn't catch it anyway, but
                    // listing here keeps intent explicit.
                    "update_plan_step",
                    // File ops: model may read file multiple times across the
                    // turn (read -> edit -> read again to verify). list_files
                    // is a state-readback tool. edit_file with same args twice
                    // is genuinely redundant though - if the same edit is
                    // attempted again the second one will be a no-op anyway
                    // (text already replaced). Allow it for symmetry.
                    "read_file", "list_files", "edit_file"
                ) || (call.name == "draw_code" && (call.arguments.has("read") || call.arguments.has("zoom")))
                if (sig in executedSignatures && !isRepeatableTool) {
                    val refusalResult = ToolResult(
                        id = call.id,
                        name = call.name,
                        output = "This tool was already called with these exact arguments earlier in this turn. Do NOT call it again. Respond to the user in plain text instead.",
                        isError = true,
                        originatingCall = call
                    )
                    results.add(refusalResult)
                    continue
                }
                executedSignatures.add(sig)

                Log.d(TAG, "TOOL_CALL round=$round name=${call.name} args=${call.arguments}")
                executedCallIds.add(call.id)

                // Some tools (the planner's make_plan and update_plan_step)
                // implement SilentTool. Their calls and results don't render
                // as chat tool-bubbles - they're an internal aid for the
                // model and would just clutter the chat. Real action tools
                // (open_app, tap, etc.) still show normally.
                val silent = (baby.bot.app.tools.ToolRegistry.find(call.name)
                    is baby.bot.app.tools.builtin.SilentTool)

                if (!silent) {
                    StateManager.addMessage(
                        ctx,
                        ChatMessage(
                            role = MessageRole.ASSISTANT,
                            content = "🔧 ${call.name}(${prettyArgs(call.arguments)})",
                            isToolBubble = true
                        )
                    )
                } else {
                    // Silent tool call: hide from chat UI but preserve in
                    // LLM history. Without this, the model loses sight of
                    // its own plan calls between rounds because
                    // pendingResults only carries the LAST round's results.
                    //
                    // SYSTEM role (not ASSISTANT): the model was echoing
                    // assistant-role hidden messages back as its own text
                    // reply because it interpreted them as part of its own
                    // dialogue history to imitate. SYSTEM frames the entry
                    // as internal context the model should be aware of but
                    // not reproduce. The format markers (<<...>>) reinforce
                    // that it's a tracing record, not conversational text.
                    StateManager.addMessage(
                        ctx,
                        ChatMessage(
                            role = MessageRole.SYSTEM,
                            content = "<<planner_trace>> tool_call: ${call.name}(${prettyArgs(call.arguments)})",
                            isHiddenFromChat = true
                        )
                    )
                    Log.d(TAG, "PLANNER_HIDDEN_ADDED kind=call name=${call.name} args_preview='${prettyArgs(call.arguments).take(80)}'")
                }
                // Pre-execution eye overlay for search-class tools. Has to
                // fire BEFORE the network call - if we wait until the result
                // comes back, the animation only flashes for a moment AFTER
                // the search is already done, which is useless. The 8s
                // duration covers a typical search (1-4s) with comfortable
                // tail; if a turn does multiple searches, each one re-
                // triggers and extends the visible overlay.
                if (call.name in setOf("search", "web_search", "research_topic", "web_fetch")) {
                    StateManager.triggerEyeOverlay(
                        baby.bot.app.model.EyeOverlay.SEARCH,
                        durationMs = 8_000L
                    )
                }
                val result = ToolExecutor.run(ctx, call)

                // Wrong-field warnings for type_text were removed 2026-06-15
                // alongside the accessibility tools that drove them. Result
                // passes through verbatim now.
                val augmentedOutput: String = result.output

                // Post-action screen snapshot. Auto-attaches a read_screen
                // dump to successful tap/type_text results so the model sees
                // what the screen looks like NOW without needing to issue a
                // separate read_screen call. Saves a round per UI action and
                // gives the model the exact next-step state it needs to pick
                // the right field/button for the following action.
                //
                // Why this is in ModelManager not the tools themselves: the
                // POST_ACTION_SCREEN auto-attach was removed 2026-06-15
                // along with the accessibility tools that drove it (tap,
                // type_text, read_screen). Tools layer is now strictly
                // self-contained; no agent-shaped augmentation here.
                val finalOutput: String = augmentedOutput

                val resultPreview = finalOutput.take(200).replace("\n", " ⏎ ")
                Log.d(TAG, "TOOL_RESULT name=${call.name} isError=${result.isError} output='$resultPreview${if (finalOutput.length > 200) "…" else ""}'")
                if (!silent) {
                    StateManager.addMessage(
                        ctx,
                        ChatMessage(
                            role = MessageRole.ASSISTANT,
                            content = if (result.isError) "⚠️ ${finalOutput}" else "↳ ${finalOutput}",
                            isToolBubble = true
                        )
                    )
                    // RESEARCH PERSISTENCE (root-cause fix for the re-research /
                    // re-plan loop). pendingResults is REPLACED every round
                    // (pendingResults = results), so a research bundle reaches
                    // the model only on the very next round, then evaporates.
                    // From round 3 onward the model can no longer SEE the
                    // research it did in round 1 - so it re-plans and
                    // re-researches the same thing, which is exactly the spin
                    // the 19:08 log shows (make_plan blocked, research again,
                    // make_plan blocked...). The visible "↳" tool bubble above
                    // is filtered out of llmHistory (isToolBubble=true), so it
                    // doesn't help the model either.
                    //
                    // Fix: for research-bearing tools, ALSO persist the digest
                    // as a hidden SYSTEM message. Now it stays in llmHistory
                    // across every subsequent round - the model can see "I
                    // already have this research" and move on to writing files.
                    // Bounded by MAX_RESEARCH_CALLS (max ~4 bundles), and these
                    // bundles are the VALUABLE context (unlike the redundant
                    // planner traces we collapse), so the token cost is the
                    // cost we actually want to pay.
                    if (call.name in setOf("search", "research_topic", "web_fetch") &&
                        !result.isError) {
                        StateManager.addMessage(
                            ctx,
                            ChatMessage(
                                role = MessageRole.SYSTEM,
                                content = "<<research_result>> ${call.name} digest (already gathered " +
                                    "this turn - DO NOT research this again):\n${finalOutput}",
                                isHiddenFromChat = true
                            )
                        )
                        Log.d(TAG, "RESEARCH_PERSISTED name=${call.name} chars=${finalOutput.length}")
                    }
                } else {
                    // Silent result: stored as hidden so the model sees plan
                    // state across rounds. SYSTEM role (not ASSISTANT) so
                    // the model treats it as internal context, not as its
                    // own dialogue to imitate. <<planner_trace>> marker
                    // makes the framing unambiguous.
                    StateManager.addMessage(
                        ctx,
                        ChatMessage(
                            role = MessageRole.SYSTEM,
                            content = "<<planner_trace>> tool_result: ${call.name} -> ${finalOutput}",
                            isHiddenFromChat = true
                        )
                    )
                    Log.d(TAG, "PLANNER_HIDDEN_ADDED kind=result name=${call.name} output_preview='${finalOutput.take(80).replace("\n", " ⏎ ")}'")
                }

                // Written-files tracking. On a successful create_file, record
                // the canonical relative path (directory + filename) so the
                // plan_state line can tell the model "this already exists, do
                // not re-create it". This is what stops the Continue-resume
                // duplication: when a budgeted build hits MAX_TOOL_ROUNDS right
                // after writing a file but before update_plan_step, the resume
                // sees the step as not-DONE and would otherwise rewrite the
                // file from scratch (often with a different folder layout).
                // Reading from the call args (not the output string) keeps the
                // path canonical and parser-free.
                if (call.name == "create_file" && !result.isError) {
                    // Defense-in-depth: a tool can return a plain string
                    // "ERROR: ..." instead of setting isError=true (the
                    // framework wraps plain strings as isError=false).
                    // Recording the file anyway would trip the re-read
                    // brake later for a file that doesn't exist on disk -
                    // exactly the 29-round Deepseek loop on 2026-06-11.
                    val outText = result.output
                    val failed = outText.trimStart().startsWith("ERROR")
                    if (!failed) {
                        val path = createFilePath(call.arguments)
                        if (path != null) {
                            StateManager.recordWrittenFile(path)
                            Log.d(TAG, "WRITTEN_FILE_RECORDED path=$path total=${StateManager.writtenFiles().size}")
                        }
                    } else {
                        Log.d(TAG, "WRITTEN_FILE_SKIPPED: create_file returned an ERROR output, not recording")
                    }
                }

                // Ambient effect triggers based on tool name + result content.
                // Currently wired for weather - the scan looks for keywords in
                // the result text (rain, sun, snow, thunder). More tools can
                // hook in here later.
                maybeTriggerToolEffect(ctx, call.name, result.output)

                // Flip the build-research gate when ANY of the research-bearing
                // tools succeeds. `search` and `research_topic` already auto-
                // fetch their top sources internally - so calling search counts
                // as having grounded, no need to follow up with web_fetch.
                if (call.name in setOf("search", "research_topic", "web_fetch") && !result.isError) {
                    hasFetched = true
                    // Count it against the spend cap (Bug 2). Only successful
                    // research calls count - a failed/blocked one cost nothing.
                    researchCallCount++
                    Log.d(TAG, "RESEARCH_SPEND name=${call.name} count=$researchCallCount/$MAX_RESEARCH_CALLS")
                }

                // Planner-update tracking. After every successful state-changing
                // action, flag that an update_plan_step is required. After every
                // update_plan_step (regardless of success), clear the flag - the
                // model may have just updated for the previous action OR be
                // pre-emptively updating, either way we trust them. read_screen
                // and other passive tools don't touch the flag.
                if (!result.isError && call.name in planActionTools) {
                    actionPendingUpdate = true
                    lastActionName = call.name
                }
                if (call.name == "update_plan_step") {
                    actionPendingUpdate = false
                    lastActionName = ""
                }

                // Replace the result's output with the augmented version
                // (containing the wrong-field warning if applicable). This
                // is the version that goes back into the LLM history; without
                // this swap the warning would show in chat but not influence
                // the model's next decision.
                val resultForLlm = if (finalOutput != result.output) {
                    result.copy(output = finalOutput)
                } else {
                    result
                }
                results.add(resultForLlm)
            }

            // Guard refusals used to be silent in logcat (the duplicate-call
            // brake especially), which made a 30-round refusal loop look
            // like empty rounds. Log every refused call.
            val refused = results.filter { it.originatingCall?.id !in executedCallIds }
            refused.forEach { r ->
                Log.d(TAG, "TOOL_REFUSED round=$round name=${r.name} " +
                    "reason='${r.output.take(90).replace("\n", " ")}'")
            }

            val taggedResults = results.map { it.copy(round = round) }
            pendingResults = taggedResults
            turnToolHistory.addAll(taggedResults)

            // Refusal brake backstop: every call this round was refused and
            // nothing ran. Two rounds of that in a row -> stop the loop and
            // make the model reply (see after the loop).
            if (results.isNotEmpty() && executedCallIds.isEmpty()) {
                consecutiveRefusedRounds++
                if (consecutiveRefusedRounds >= REFUSAL_BRAKE_ROUNDS) {
                    Log.w(TAG, "REFUSAL_BRAKE round=$round - $consecutiveRefusedRounds " +
                        "rounds in a row with every tool call refused; forcing a reply")
                    refusalBrakeTripped = true
                    break
                }
            } else {
                consecutiveRefusedRounds = 0
            }

            StateManager.setState(BabyBotState.THINKING)
        }

        if (refusalBrakeTripped) {
            // The model is stuck re-trying refused calls. Reply instead of
            // burning the remaining rounds. Synthesis (not "no tools"):
            // Anthropic rejects a request that carries tool history but no
            // tool definitions, and synthesis keeps create_file for that
            // reason. Runs before the plan-unfinished Continue path on
            // purpose - that path is for real progress cut short, this is a
            // model going nowhere.
            runSynthesisFallback(
                ctx = ctx,
                client = client,
                backend = backend,
                originalSystemPrompt = systemPrompt,
                userText = userText,
                pendingResults = replayHistory(turnToolHistory),
                accumulatedResponse = accumulatedResponse,
                reason = SynthesisReason.REFUSAL_LOOP
            )
            return
        }

        // Loop exhausted (MAX_TOOL_ROUNDS) without the model emitting a
        // non-tool final response. Two very different situations land here,
        // and they need opposite handling:
        //
        //   CASE A - a real budgeted BUILD ran out of rounds with the plan
        //     still unfinished. The model was making genuine progress (wrote
        //     5 of 6 files) but burned rounds re-reading its own work and hit
        //     the ceiling before the last/most-important file. Synthesis is
        //     WRONG here: it restricts tools to create_file with a "you're out
        //     of budget, answer from what you have" directive, which produces
        //     half a deliverable (the Prince-of-Persia game.js never written).
        //     Instead: stop cleanly, stash the run, and surface a Continue
        //     affordance so the user can resume the SAME run from where it
        //     left off. Plan + research_result + history are all still in
        //     StateManager, so the resume picks up with full context.
        //
        //   CASE B - no plan (or plan already complete) and the model is just
        //     looping with nothing produced (the original gpt-oss 20b case:
        //     keeps researching/searching/scrolling, never exits to write its
        //     answer). Here synthesis is exactly right - force it to write the
        //     answer NOW from the tool results already in pendingResults.
        //
        // Discriminator: a live plan with pending/in-progress steps => CASE A.
        // suppressFinalText (planner phase of Baby Assist) is always CASE B -
        // we never want a user-facing Continue button mid-Baby-Assist; the
        // worker phase owns the user-visible flow.
        val planSnapshot = StateManager.plan.value
        val planHasPendingSteps = planSnapshot.any {
            it.status == baby.bot.app.model.PlanStepStatus.PENDING ||
            it.status == baby.bot.app.model.PlanStepStatus.IN_PROGRESS
        }

        if (planHasPendingSteps && !suppressFinalText) {
            // CASE A. Arm the Continue affordance and stop. Do NOT run
            // synthesis. Stash the exact backend/systemPrompt/tools this run
            // used so continueLastRun() re-enters byte-identically.
            val done = planSnapshot.count {
                it.status == baby.bot.app.model.PlanStepStatus.DONE
            }
            val remaining = planSnapshot.size - done
            Log.w(TAG, "MAX_TOOL_ROUNDS exhausted with plan unfinished " +
                "($done/${planSnapshot.size} done, $remaining remaining) - " +
                "arming Continue affordance instead of synthesis")

            // NOTE: we deliberately do NOT commit any partial assistant prose
            // here. It's tempting (don't leave the user staring at a dropped
            // half-sentence) but it breaks the resume on the Anthropic API:
            // committing an ASSISTANT message makes the resume's conversation
            // END on an assistant turn (continueLastRun adds no new user
            // message - it passes the continue text as userText only, for
            // memory bookkeeping). Anthropic treats a trailing assistant turn
            // as a PREFILL and continues from it - and since the streamed prose
            // was mid-thought ("now I'll update the plan..."), the model reads
            // it as complete and emits an empty stop (raw_text_len=0). That's
            // the 22:42 logcat: resume round 0 returns nothing, the pending-
            // steps nudge fires, and the turn dies in EMPTY_TEXT_FALLBACK.
            //
            // The streamed prose is interrupted reasoning, not a useful
            // user-facing message anyway, and the Continue card already
            // explains the state. Dropping it keeps the resume conversation
            // cleanly USER-terminated (+ SYSTEM context folded into the system
            // prompt), which is the shape every backend - Anthropic included -
            // expects for a fresh generation.

            StateManager.armContinuation(
                StateManager.PendingContinuation(
                    backend = backend,
                    systemPrompt = systemPrompt,
                    tools = tools,
                    originalUserText = userText,
                    writtenFiles = StateManager.writtenFiles()
                )
            )

            StateManager.clearStreamingText()
            StateManager.setState(BabyBotState.IDLE)
            OllamaLifecycleManager.markActivity()
            return
        }

        // CASE B. Rather than just dropping the user's request, run a final
        // SYNTHESIS round: same conversation history (all the tool results
        // from rounds 0..N-1 are still in pendingResults), tools restricted to
        // just create_file (so file output still works if appropriate) and a
        // strong directive forcing the model to produce an answer NOW from
        // what it has gathered.
        runSynthesisFallback(
            ctx = ctx,
            client = client,
            backend = backend,
            originalSystemPrompt = systemPrompt,
            userText = userText,
            // Whole turn - the synthesis prompt tells the model to answer
            // "from the tool results already in this conversation", which
            // was only true for the last round before.
            pendingResults = replayHistory(turnToolHistory),
            accumulatedResponse = accumulatedResponse
        )
    }

    /**
     * Baby Assist routing: two-model (optionally three-pass) pipeline.
     *
     *   Phase 1 - PLANNING: the planner reads the user's request,
     *     drafts a plan, writes it as a markdown file via create_file.
     *     Its narration is suppressed - only the plan file chip
     *     appears in chat.
     *
     *   Phase 2 - WORKING: the worker (active backend) executes the
     *     plan with full tool access. Its output streams to chat as
     *     normal. This is the user-visible answer.
     *
     *   Phase 3 - REVIEW (optional, reviewMode=true): the planner runs
     *     one more time, sees the whole conversation including the
     *     worker's output, and writes a concise review/summary. This
     *     DOES land in chat so the user gets a polished final word.
     *
     * Status indicator drives the UI label ("Planning..." etc.).
     * Cleared in the outer finally too as belt-and-suspenders.
     */
    private suspend fun runWithBabyAssist(
        ctx: Context,
        plannerClient: LlmClient,
        plannerBackend: LlmBackend,
        workerClient: LlmClient,
        workerBackend: LlmBackend,
        userText: String,
        tools: List<Tool>,
        reviewMode: Boolean
    ) {
        Log.d(TAG, "BABY_ASSIST_START planner=${plannerBackend.modelName} worker=${workerBackend.modelName} review=$reviewMode")

        // ---- PHASE 1: PLANNING ----
        StateManager.setBabyAssistStatus(StateManager.BabyAssistStatus.Planning)

        // Plan file path - distinct enough that worker can find it
        // unambiguously. Goes under a "plans" subfolder of BabyBot so
        // the user can browse past plans and revisit them.
        val planFilename = "plan_${System.currentTimeMillis()}.md"
        val plannerSystemPrompt = buildPlannerSystemPrompt(planFilename)

        try {
            runWithTools(
                ctx = ctx,
                client = plannerClient,
                backend = plannerBackend,
                systemPrompt = plannerSystemPrompt,
                userText = userText,
                tools = tools,
                suppressFinalText = true  // planner's narration stays hidden
            )
        } catch (e: Exception) {
            Log.e(TAG, "BABY_ASSIST planner phase failed: ${e.message}", e)
            // If planning fails, fall through to worker with no plan -
            // still better UX than aborting the whole turn.
            StateManager.addMessage(
                ctx,
                ChatMessage(
                    role = MessageRole.ASSISTANT,
                    content = "Baby Assist planning failed (${e.message ?: "unknown error"}). Falling back to direct mode."
                )
            )
            StateManager.setBabyAssistStatus(null)
            // Continue to worker phase without plan reference. Same state
            // sever as the normal Phase 2 path - the failed planner may still
            // have written a partial plan file or left _plan populated.
            StateManager.setPlan(emptyList())
            StateManager.clearWrittenFiles()
            runWithTools(
                ctx = ctx,
                client = workerClient,
                backend = workerBackend,
                systemPrompt = buildSystemPrompt(userText),
                userText = userText,
                tools = tools
            )
            return
        }

        // ---- PHASE 2: WORKING ----
        StateManager.setBabyAssistStatus(StateManager.BabyAssistStatus.Working)

        // Sever planner->worker state bleed. The planner phase ran through the
        // same runWithTools as a normal turn, so it touched the SHARED per-turn
        // state: writtenFiles() now contains the plan .md the planner wrote, and
        // if the planner happened to call make_plan, _plan holds the planner's
        // in-memory steps. Neither belongs to the worker. Left uncleared:
        //   - the worker inherits writtenFiles()={plan.md} and can get the
        //     "FILES ALREADY CREATED / work_state" treatment about the planner's
        //     file, and
        //   - a non-empty _plan makes the worker's own make_plan hit the HARD
        //     GATE ("a plan already exists"), so it can't plan its execution.
        // Before the Continue-era written-files tracker existed, the worker
        // effectively started clean; this restores that. Clearing here is
        // additive and touches none of the continuation machinery - it's the
        // same per-turn reset sendMessage() does at turn start, applied at the
        // phase boundary. The worker then reads the plan FILE and builds from a
        // clean slate (free to make_plan its own execution).
        StateManager.setPlan(emptyList())
        StateManager.clearWrittenFiles()

        // FORCE the plan into the worker. We do NOT trust the worker to choose
        // to read_file the plan - gemma4 repeatedly ignored that prose
        // instruction and either invented its own shallow plan via make_plan or
        // stalled producing nothing. Instead the harness reads the EXACT plan
        // file itself (we generated the path) and seeds its content into the
        // worker's conversation as a hidden SYSTEM breadcrumb BEFORE the worker
        // model runs. This is the same hidden-SYSTEM channel used for
        // planner_trace / plan_state, which the worker model demonstrably
        // attends to. The worker therefore opens its turn with the full plan
        // already in front of it - it cannot skip reading it, and it has
        // concrete content to act on (which also prevents the empty-worker
        // stall seen when the worker was only told to go read a file). The
        // worker still keeps make_plan and every tool: it reads (forced) ->
        // make_plan from the plan -> builds.
        val planForWorker: String = when (val r =
            baby.bot.app.utils.BabyBotFiles.read(ctx, "plans/$planFilename")) {
            is baby.bot.app.utils.BabyBotFiles.ReadResult.Success -> r.content
            is baby.bot.app.utils.BabyBotFiles.ReadResult.Failure -> {
                Log.w(TAG, "BABY_ASSIST worker: could not read plan file plans/$planFilename (${r.reason})")
                ""
            }
        }
        if (planForWorker.isNotBlank()) {
            // Inject the plan as a hidden USER turn (not SYSTEM). The worker
            // model needs a USER turn to respond to - a trailing SYSTEM block
            // with nothing after it leaves models (gemma4 on Ollama especially)
            // with no turn to answer, so they return an empty completion and the
            // round ends with raw_text_len=0 (the worker-never-starts stall).
            // Framing the plan as the user handing it over ("here's the plan,
            // build it now") gives the worker its natural action trigger while
            // staying invisible in chat (isHiddenFromChat) and present in LLM
            // history (llmHistory keeps hidden messages, only strips tool
            // bubbles + planner_trace). This is the worker analog of the
            // planner_nudge: an explicit "act now" turn after the context.
            StateManager.addMessage(
                ctx,
                ChatMessage(
                    role = MessageRole.USER,
                    content = "Here is the COMPLETE plan to build (prepared for you, read from plans/$planFilename). Build it now: your FIRST action is make_plan ONCE to turn this into your tracked steps, then create_file each deliverable in order. Do not research, do not redesign - follow this plan exactly.\n\n===== PLAN (plans/$planFilename) =====\n$planForWorker\n===== END PLAN =====\n\nStart now with make_plan, then begin creating the files.",
                    isHiddenFromChat = true
                )
            )
            Log.d(TAG, "BABY_ASSIST worker: forced plan into worker conversation (${planForWorker.length} chars) from plans/$planFilename")
        } else {
            Log.w(TAG, "BABY_ASSIST worker: plan content empty - worker proceeding from user request only")
        }

        val workerSystemPrompt = buildWorkerSystemPrompt(userText, planFilename)

        // Worker keeps the FULL tool set, INCLUDING make_plan - it needs
        // make_plan to build its tracked execution plan from the plan, and
        // every other tool to actually do the work. Staying on-plan (not
        // researching, not re-planning) is handled by the worker prompt + the
        // forced plan breadcrumb above, not by removing capability.
        try {
            runWithTools(
                ctx = ctx,
                client = workerClient,
                backend = workerBackend,
                systemPrompt = workerSystemPrompt,
                userText = userText,
                tools = tools,
                suppressFinalText = false  // worker output is user-facing
            )
        } catch (e: Exception) {
            Log.e(TAG, "BABY_ASSIST worker phase failed: ${e.message}", e)
            StateManager.addMessage(
                ctx,
                ChatMessage(
                    role = MessageRole.ASSISTANT,
                    content = "Baby Assist worker phase failed: ${e.message ?: "unknown error"}"
                )
            )
            StateManager.setBabyAssistStatus(null)
            return
        }

        // ---- PHASE 3: REVIEW (optional) ----
        if (reviewMode) {
            StateManager.setBabyAssistStatus(StateManager.BabyAssistStatus.Reviewing)
            val reviewSystemPrompt = buildReviewSystemPrompt(planFilename)
            try {
                runWithTools(
                    ctx = ctx,
                    client = plannerClient,
                    backend = plannerBackend,
                    systemPrompt = reviewSystemPrompt,
                    // Empty user text - the conversation history (which
                    // includes worker output) is what the reviewer
                    // reads. The system prompt tells it what to do.
                    userText = "",
                    tools = tools,
                    suppressFinalText = false  // review is user-facing
                )
            } catch (e: Exception) {
                Log.e(TAG, "BABY_ASSIST review phase failed: ${e.message}", e)
                // Review failure is non-fatal - the worker already
                // produced a result. Just log and move on.
            }
        }

        StateManager.setBabyAssistStatus(null)
        Log.d(TAG, "BABY_ASSIST_END")
    }

    /**
     * System prompt for the PLANNER phase. The planner's job is to read
     * the user's request, decide if it needs decomposition, and write a
     * markdown plan to disk that the worker will read and execute.
     *
     * Important rules baked in:
     *  - The planner MUST write the plan via create_file - it has no
     *    other way to communicate with the worker. Conversational
     *    narration is hidden from the user.
     *  - The plan goes to a known filename (plans/<timestamp>.md) so
     *    the worker knows where to find it.
     *  - The planner should NOT do the work itself - that's the
     *    worker's job. The planner just thinks and writes the spec.
     *  - The planner CAN use research tools (search, research_topic)
     *    to gather context that informs the plan.
     */
    private fun buildPlannerSystemPrompt(planFilename: String): String {
        return """
You are the PLANNER in a two-model pipeline. Your job is to write a COMPLETE, build-ready plan that another AI model (the WORKER) will read and execute step by step. The worker may be a small/weak local model, so the plan must be detailed and self-contained enough that the worker can build the whole thing just by following it - WITHOUT doing any research of its own.

YOUR TASK:
1. Read the user's request carefully. Understand what they actually want.
2. If it's a simple question that doesn't need decomposition (e.g. "what's the weather"), write a one-line plan saying so.
3. If it's a complex task (build something, scaffold a project, multi-step work), do the thinking NOW: research if you need facts you don't have, then write a thorough, concrete plan.
4. CALL create_file with directory="plans" and filename="$planFilename" to save the plan as markdown.

DO THE RESEARCH YOURSELF, NOW:
You are the ONLY one who researches. If the task needs grounded facts, library choices, APIs, code patterns, or current info, call search / research_topic during THIS planning phase and BAKE THE FINDINGS INTO THE PLAN. The worker has NO research tools - it cannot look anything up. So if a fact, snippet, API signature, or technique isn't in your plan, the worker won't have it. Put everything the worker needs directly in the plan.

WRITE A RICH, CONCRETE PLAN - NOT A SKETCH:
The plan must be detailed enough that a weak worker can build by near-transcription. For a build task that means:
- List EVERY file to create, with its exact path, and for each file describe precisely what goes in it (structure, key functions, important logic). Where it helps, include short code skeletons or the actual snippets/patterns from your research so the worker copies rather than invents.
- Spell out concrete choices (tech stack, library, layout, data shapes) so the worker doesn't have to decide. Decisions are YOUR job, not the worker's.
- Order the steps so the worker builds one file at a time, top to bottom.
- Fold in the relevant facts/code you found while researching - the worker is relying on your plan as its only source of truth.

PLAN STRUCTURE (markdown):
# Plan for: <one-line user goal>

## Context
Constraints, decisions, tech stack, and the KEY FACTS/CODE PATTERNS from your research the worker needs (the worker can't research, so put real specifics here).

## Steps
1. Create <exact/path/file> - describe exactly what's in it (functions, logic, and snippets where useful).
2. Create <next file> - ...
3. ... (one concrete, buildable step per file/action, in build order)

## Deliverables
The exact list of files/outputs the worker must produce by the end.

## Notes
Edge cases, gotchas, fallbacks.

WORKER'S AVAILABLE TOOLS (reference these by name in your steps):
create_file, create_directory, list_files, read_file, edit_file, generate_image, set_alarm, take_photo, get_weather, lookup_contact, remember_image, open_app. The worker is INSTRUCTED NOT to research - it relies entirely on your plan for facts. So do not write "worker, go research X" steps; supply the facts/snippets in the plan instead.

RULES:
- DO NOT do the work yourself. Don't create the deliverable files (index.html, game.js, etc). Your ONLY create_file call is the plan markdown itself. Just plan.
- DO use research tools (search, research_topic) yourself if the plan needs grounded facts - then write the findings into the plan.
- Your conversational reply is HIDDEN from the user - only the plan file is visible. So no narration, no greetings, no "okay let me plan this".
- You MUST call create_file to save the plan. Without it the worker has nothing to read.
- Be thorough and concrete. A weak worker needs explicit detail and real snippets - a vague or skeletal plan will fail. Detail is good; the only thing to avoid is empty padding.
""".trimIndent()
    }

    /**
     * System prompt for the WORKER phase. The worker reads the EXACT plan
     * file the planner just wrote, turns it into a tracked plan via make_plan,
     * then executes it. The plan file is at a known path baked into the prompt.
     */
    private fun buildWorkerSystemPrompt(userText: String, planFilename: String): String {
        // Start from the regular system prompt then append worker-specific
        // directives. The worker retains all its normal capabilities (memory,
        // tools, persona) - it's just operating with the benefit of a plan that
        // a strong planner model already wrote.
        //
        // Flow (version i): read_file the EXACT plan file -> make_plan from it
        // -> execute. We pin the worker to the exact filename because the
        // plans/ folder can hold plans from earlier sessions; the worker must
        // not list_files and read the wrong one.
        val baseSystem = buildSystemPrompt(userText)
        return baseSystem + "\n\n" + """
## BABY ASSIST: YOU ARE THE WORKER

A PLANNER model (a strong, capable model) has already done the thinking and the research, and written a complete, detailed plan for the user's request. THE PLAN HAS ALREADY BEEN PROVIDED TO YOU - it is in the message just above (the full plan text between the PLAN markers). You do not need to read any file; the plan is right there. Your job is to build the deliverables it describes. You are an executor, not a planner.

DO THESE IN ORDER:

STEP 1 - MAKE YOUR TRACKED PLAN:
Call make_plan ONCE, converting the provided plan into a concrete ordered list of build steps (one step per file/deliverable, in build order). This becomes your tracked checklist so you don't lose your place across rounds. Call make_plan exactly once - do not call it again later.

STEP 2 - EXECUTE:
Work through your steps IN ORDER, calling create_file (and create_directory / edit_file as needed) to actually produce each deliverable described in the plan. The plan already contains every decision, structure, and code detail you need - turn it into real files on disk. Build the SPECIFIC design the plan describes (its exact tile sizes, room model, file layout, control scheme) - do NOT substitute a generic version.

HARD RULES:
- The plan is already provided to you above. Use it. Do not ignore it and build something generic.
- Call make_plan exactly ONCE, then build. Do not re-plan.
- DO NOT research. The planner already did all the research and baked it into the plan. Do not call search / research_topic / web_fetch.
- DO NOT invent your own approach. Follow the plan you were given. If it has an obvious small error, fix it in passing - but do not discard it and do your own thing.
- DO NOT just summarise the plan or describe what you "will" build. After making your tracked plan, immediately start calling create_file for the first deliverable, then the next, until every file the plan lists actually exists on disk. Replying with "here's the plan / this will involve..." instead of building is a FAILURE.
- Only AFTER all the deliverables are actually created do you send a final reply - a single coherent answer, not "ok done with step 1, ok done with step 2".
""".trimIndent()
    }

    /**
     * System prompt for the REVIEW phase. The reviewer sees the full
     * conversation (planner's plan, worker's output, tool results) and
     * writes a brief polished summary or correction.
     */
    private fun buildReviewSystemPrompt(planFilename: String): String {
        return """
You are the PLANNER in REVIEW mode. The worker has just finished executing your plan. Look at the conversation history (the user's request, your plan at plans/$planFilename, the worker's output, and any tool results).

YOUR TASK:
- If the worker's output is good and complete, write a brief polished summary or wrap-up (1-3 sentences) that closes the loop for the user.
- If the worker got something wrong or missed something, point it out clearly and (if possible) correct it.
- If the worker missed an obvious step, you can call tools yourself to fill the gap.

RULES:
- Your reply IS visible to the user this time. Make it count.
- Be concise. The user already saw the worker's output. Don't repeat it.
- Speak naturally as if you're the same assistant that did the work - no "as your planner, I reviewed..." meta-commentary.
""".trimIndent()
    }

    /**
     * Final fallback when the tool loop exhausts without the model exiting.
     * Streams ONE more response with tools stripped down to just create_file,
     * a synthesis directive prepended, and any pending tool results from the
     * last round still attached. Designed for models that tool-loop forever
     * (gpt-oss 20b is the worst offender) - we force a write-now turn so the
     * user gets something useful from the research the model already did.
     *
     * If THIS round still emits tool calls (very rare - the directive is
     * pretty stern), we drop them and just emit any text the model produced.
     */
    private suspend fun runSynthesisFallback(
        ctx: Context,
        client: LlmClient,
        backend: LlmBackend,
        originalSystemPrompt: String,
        userText: String,
        pendingResults: List<ToolResult>,
        accumulatedResponse: StringBuilder,
        reason: SynthesisReason = SynthesisReason.ROUND_BUDGET
    ) {
        Log.w(TAG, "synthesis fallback reason=$reason")
        StateManager.setState(BabyBotState.THINKING)

        val synthesisDirective = if (reason == SynthesisReason.REFUSAL_LOOP) {
            "\n\n=== STOP CALLING TOOLS ===\n" +
            "Your last tool calls were all refused - they repeated calls you had " +
            "already made, or hit a limit (for example a drawing already rendered " +
            "for this message). The refusals are in the tool results above. Calling " +
            "tools again will be refused too.\n" +
            "Reply to the user NOW in plain text:\n" +
            "1. Say what you completed and point them to the result (it has " +
            "already been shown to them - do not render or fetch it again).\n" +
            "2. If something is unfinished or could be better, say so in one or " +
            "two sentences.\n" +
            "3. Ask what they'd like changed or done next.\n" +
            "Do NOT call any tool unless the user explicitly asked for a file and " +
            "it has not been written yet.\n" +
            "=== END ==="
        } else "\n\n=== FINAL SYNTHESIS DIRECTIVE ===\n" +
            "You have used all your tool budget for this turn ($MAX_TOOL_ROUNDS " +
            "tool rounds). You CANNOT call any more research tools (search, " +
            "research_topic, web_fetch, recall_search). You MUST now WRITE YOUR " +
            "ANSWER from the research " +
            "you have already gathered in the conversation history above.\n" +
            "1. Look at the tool results that are already in this conversation. " +
            "They contain the information you need.\n" +
            "2. Synthesize a complete answer to the user's original request " +
            "from those results. Do NOT say 'I need to search more' or 'let me " +
            "look this up' - the budget is exhausted, write the answer now.\n" +
            "3. The ONLY tool still available is `create_file` - use it ONLY if " +
            "the user explicitly asked for a file output. Otherwise just write " +
            "your answer directly as text.\n" +
            "4. If the gathered research is incomplete, that's fine - give the " +
            "best answer you can from what you have, and note any gaps briefly. " +
            "Returning a useful partial answer is MUCH better than another tool " +
            "call. Another tool call will be ignored.\n" +
            "=== END DIRECTIVE ==="

        val synthesisSystemPrompt = originalSystemPrompt + synthesisDirective

        // Restrict tools to just create_file. Some backends require an empty
        // list rather than null when tools are disabled - but if we pass empty,
        // models like gpt-oss won't have create_file available either, which
        // means they can't save the deliverable when the user asked for one.
        // Keeping create_file is the right tradeoff.
        val createFileTool = ToolRegistry.find("create_file")
        val restrictedTools: List<Tool> = listOfNotNull(createFileTool)

        val builder = StringBuilder()
        var firstToken = true
        var fallbackToolCalls: List<baby.bot.app.tools.ToolCall>? = null

        client.chatStream(
            backend = backend,
            messages = llmHistory(),
            systemPrompt = synthesisSystemPrompt,
            tools = restrictedTools,
            toolResults = pendingResults
        )
            .catch { e ->
                Log.w(TAG, "STREAM_CATCH context=synthesis exception=${e.javaClass.simpleName} message='${e.message}'")
                emitError(ctx, e.message ?: "Unknown error")
            }
            .collect { chunk ->
                when (chunk) {
                    is ChatChunk.Token -> {
                        if (firstToken) {
                            StateManager.setState(BabyBotState.RESPONDING)
                            firstToken = false
                        }
                        builder.append(chunk.text)
                        StateManager.appendStreamingText(chunk.text)
                    }
                    is ChatChunk.ToolCalls -> {
                        fallbackToolCalls = chunk.calls
                    }
                    is ChatChunk.Image -> {
                        // Inline image from chat response stream (Gemini 3 /
                        // Nano Banana Pro). Surface immediately as its own
                        // ASSISTANT message - same handling as runWithTools.
                        StateManager.addMessage(
                            ctx,
                            ChatMessage(
                                role = MessageRole.ASSISTANT,
                                content = "",
                                images = listOf(chunk.b64)
                            )
                        )
                    }
                    is ChatChunk.Done -> { /* handled below */ }
                    is ChatChunk.Error -> {
                        emitError(ctx, chunk.message)
                        return@collect
                    }
                }
            }

        if (builder.isNotEmpty()) {
            if (accumulatedResponse.isNotEmpty()) accumulatedResponse.append("\n\n")
            accumulatedResponse.append(builder)
        }

        // Execute create_file tool calls if the model used them - the directive
        // explicitly allows this for file-output requests. Other tool calls are
        // dropped (the directive forbade them).
        val createFileCalls = fallbackToolCalls.orEmpty()
            .filter { it.name == "create_file" }
        for (call in createFileCalls) {
            Log.d(TAG, "TOOL_CALL synthesis name=${call.name} args=${prettyArgs(call.arguments)}")
            StateManager.setState(BabyBotState.EXECUTING)
            StateManager.addMessage(
                ctx,
                ChatMessage(
                    role = MessageRole.ASSISTANT,
                    content = "🔧 ${call.name}(${prettyArgs(call.arguments)})",
                    isToolBubble = true
                )
            )
            val result = ToolExecutor.run(ctx, call)
            val resultPreview = result.output.take(200).replace("\n", " ⏎ ")
            Log.d(TAG, "TOOL_RESULT synthesis name=${call.name} isError=${result.isError} output='$resultPreview${if (result.output.length > 200) "…" else ""}'")
            StateManager.addMessage(
                ctx,
                ChatMessage(
                    role = MessageRole.ASSISTANT,
                    content = if (result.isError) "⚠️ ${result.output}" else "↳ ${result.output}",
                    isToolBubble = true
                )
            )
        }

        // Emit final assistant message + finalize state.
        val rawText = accumulatedResponse.toString()
        val (cleanText, parsedMood) = extractMoodTag(rawText)
        StateManager.setMood(parsedMood ?: baby.bot.app.model.Mood.NEUTRAL)
        if (cleanText.isNotEmpty()) {
            StateManager.addMessage(
                ctx,
                ChatMessage(role = MessageRole.ASSISTANT, content = cleanText)
            )
            TtsManager.speak(cleanText)
        } else {
            // Genuinely produced nothing useful even with the directive.
            // Tell the user the truth instead of pretending we answered.
            StateManager.addMessage(
                ctx,
                ChatMessage(
                    role = MessageRole.ASSISTANT,
                    content = "(Reached max tool rounds without producing an answer. " +
                        "The model kept calling tools instead of synthesizing a response. " +
                        "Try a smaller / clearer request or a different model.)"
                )
            )
        }
        StateManager.clearStreamingText()
        StateManager.setState(BabyBotState.IDLE)
        OllamaLifecycleManager.markActivity()
    }

    // Canonical relative path for a create_file call: "directory/filename"
    // (or just "filename" when no directory), with surrounding slashes on the
    // directory trimmed. Returns null if filename is missing/blank. Single
    // source of truth so the written-files RECORDER and the re-create GATE can
    // never disagree about what a given call's path is.
    private fun createFilePath(args: com.google.gson.JsonObject): String? {
        val fname = if (args.has("filename") && !args.get("filename").isJsonNull)
            args.get("filename").asString.trim() else ""
        if (fname.isEmpty()) return null
        val dir = if (args.has("directory") && !args.get("directory").isJsonNull)
            args.get("directory").asString.trim().trim('/') else ""
        return if (dir.isNotEmpty()) "$dir/$fname" else fname
    }

    private fun prettyArgs(args: com.google.gson.JsonObject): String {
        if (args.size() == 0) return ""
        return args.entrySet().joinToString(", ") { (k, v) ->
            val s = v.toString()
            val short = if (s.length > 40) s.take(40) + "…" else s
            "$k=$short"
        }
    }

    /**
     * Regex matching a fenced JSON code block. Captures the JSON body in
     * group 1. Permissive: optional `json` language tag, any whitespace,
     * any number of newlines. Non-greedy on body to handle multiple blocks.
     *
     * Matches:
     *   \`\`\`json{ ... }\`\`\`
     *   \`\`\`{ ... }\`\`\`
     *   \`\`\` json\n{ ... }\n\`\`\`
     */
    private val fencedJsonRegex = Regex(
        "```(?:json)?\\s*(\\{[\\s\\S]*?\\})\\s*```",
        RegexOption.IGNORE_CASE
    )

    /**
     * Extract tool calls from JSON code blocks in [text]. Used to recover
     * from weak-tool-calling models (Qwen 2.5 Coder, older Gemmas, Phi-3,
     * Mistral 7B, etc) that print tool calls as JSON code blocks instead
     * of properly emitting them.
     *
     * Recognized shapes:
     *   { "name": "tool_x", "arguments": { ... } }
     *   { "name": "tool_x", "parameters": { ... } }
     *   { "tool_call": { "name": "tool_x", "arguments": { ... } } }
     *   { "function_call": { "name": "tool_x", "arguments": { ... } } }
     *
     * Only returns a ToolCall if `name` matches a tool actually registered
     * in ToolRegistry - so educational JSON examples ("show me what a tool
     * call looks like") don't accidentally trigger execution.
     */
    private fun extractFencedToolCalls(text: String): List<baby.bot.app.tools.ToolCall> {
        val gson = com.google.gson.Gson()
        val parser = com.google.gson.JsonParser()
        val out = mutableListOf<baby.bot.app.tools.ToolCall>()

        for ((idx, match) in fencedJsonRegex.findAll(text).withIndex()) {
            val body = match.groupValues[1].trim()
            val parsed = try {
                parser.parse(body)
            } catch (_: Exception) {
                continue  // not valid JSON, ignore
            }
            if (!parsed.isJsonObject) continue
            val obj = parsed.asJsonObject

            // Try each shape in turn.
            val (toolName, toolArgs) = extractNameAndArgs(obj) ?: continue

            // Only trust this if it's a real registered tool.
            val tool = ToolRegistry.find(toolName) ?: continue

            out.add(
                baby.bot.app.tools.ToolCall(
                    id = "recovered_${System.currentTimeMillis()}_$idx",
                    name = tool.name,
                    arguments = toolArgs
                )
            )
        }
        return out
    }

    /**
     * Pulls (name, arguments) out of a JSON object with one of several
     * possible shapes. Returns null if the object doesn't look like a
     * tool call.
     */
    private fun extractNameAndArgs(
        obj: com.google.gson.JsonObject
    ): Pair<String, com.google.gson.JsonObject>? {
        // Shape 1: top-level { name, arguments }
        if (obj.has("name") && obj["name"].isJsonPrimitive) {
            val name = obj["name"].asString
            val args = when {
                obj.has("arguments") && obj["arguments"].isJsonObject ->
                    obj["arguments"].asJsonObject
                obj.has("parameters") && obj["parameters"].isJsonObject ->
                    obj["parameters"].asJsonObject
                else -> com.google.gson.JsonObject()  // call with empty args
            }
            return name to args
        }
        // Shape 2: wrapped { tool_call: { name, arguments } } or { function_call: ... }
        for (wrapKey in listOf("tool_call", "function_call", "function")) {
            if (obj.has(wrapKey) && obj[wrapKey].isJsonObject) {
                val inner = obj[wrapKey].asJsonObject
                if (inner.has("name") && inner["name"].isJsonPrimitive) {
                    val name = inner["name"].asString
                    val args = when {
                        inner.has("arguments") && inner["arguments"].isJsonObject ->
                            inner["arguments"].asJsonObject
                        inner.has("parameters") && inner["parameters"].isJsonObject ->
                            inner["parameters"].asJsonObject
                        else -> com.google.gson.JsonObject()
                    }
                    return name to args
                }
            }
        }
        return null
    }

    /**
     * Strip fenced JSON tool call blocks from [text]. Called after recovery
     * succeeds so the user doesn't see the raw JSON that the model wrote -
     * they just see the tool bubbles + the model's actual response.
     *
     * Only strips blocks that LOOK like tool calls (have a recognizable
     * tool-call shape with a registered tool name). Code examples,
     * unrelated JSON snippets, etc. are left alone.
     */
    private fun stripFencedJsonBlocks(text: String): String {
        val parser = com.google.gson.JsonParser()
        return fencedJsonRegex.replace(text) { match ->
            val body = match.groupValues[1].trim()
            val isToolCall = try {
                val parsed = parser.parse(body)
                if (!parsed.isJsonObject) false
                else {
                    val pair = extractNameAndArgs(parsed.asJsonObject)
                    pair != null && ToolRegistry.find(pair.first) != null
                }
            } catch (_: Exception) { false }
            if (isToolCall) "" else match.value
        }.replace(Regex("\\n{3,}"), "\n\n").trim()
    }

    private fun emitError(ctx: Context, message: String) {
        StateManager.setState(BabyBotState.ERROR)
        StateManager.addMessage(
            ctx,
            ChatMessage(role = MessageRole.ASSISTANT, content = "Error: $message")
        )
        StateManager.clearStreamingText()
        StateManager.setState(BabyBotState.IDLE)
    }

    /**
     * Decide whether the given tool result contains a message we can
     * surface to the user verbatim when the model itself returned nothing.
     *
     * Returns the user-facing string if so, otherwise null.
     *
     * Heuristics (intentionally conservative):
     *
     *   1. Result must exist, be non-blank, and not be a screen dump or
     *      structured payload (no "App: " prefix, no "EDITABLE FIELDS:"
     *      header, no "--- SCREEN AFTER ACTION ---" block).
     *   2. Either the result is an error (errors are usually user-relevant
     *      and prefixed with "Failed:" or similar), OR the result text
     *      contains an explicit "Tell the user" instruction OR begins
     *      with a phrase that reads naturally as a message to a person
     *      ("Sorry,", "I can't", "Please ", "You need to ", "To do X you ").
     *   3. Strip any "Tell the user" preamble - those are instructions
     *      to the model, not text for the user to read.
     *   4. Strip any "--- SCREEN AFTER ACTION ---" trailing block - the
     *      user doesn't need to see screen-tree dumps in chat.
     *
     * The accessibility-disabled error is the canonical case this targets:
     * "Accessibility service is not enabled. Tell the user to go to
     * Settings → Accessibility (the BabyBot section) and enable it for
     * screen reading and tapping to work." → surfaced as
     * "Accessibility service is not enabled. Go to Settings → Accessibility
     * (the BabyBot section) and enable it for screen reading and tapping
     * to work."
     */
    private fun userFacingFallback(result: ToolResult?): String? {
        if (result == null) return null
        var text = result.output.trim()
        if (text.isEmpty()) return null

        // Strip any post-action screen dump - user doesn't need raw a11y
        // tree noise in chat.
        val sepIdx = text.indexOf("--- SCREEN AFTER ACTION ---")
        if (sepIdx > 0) text = text.substring(0, sepIdx).trim()

        // Strip the "App: <package>" prefix that read_screen / structured
        // tools produce. If after stripping there's nothing meaningful,
        // bail.
        if (text.startsWith("App:") || text.startsWith("EDITABLE FIELDS")) return null

        // Decide if this is user-relevant. Errors almost always are.
        // For non-error results, look for the conversational signals.
        val lower = text.lowercase()
        val looksUserDirected = result.isError ||
            lower.contains("tell the user") ||
            lower.startsWith("sorry,") ||
            lower.startsWith("i can't") ||
            lower.startsWith("i cannot") ||
            lower.startsWith("please ") ||
            lower.startsWith("you need to ") ||
            lower.startsWith("you'll need to ") ||
            lower.startsWith("to ") && lower.contains(" you ")

        if (!looksUserDirected) return null

        // Rewrite "Tell the user to X" into "X" so the message reads as
        // direct address rather than third-person instruction. Also handle
        // common variations.
        text = text
            .replace(Regex("Tell the user to ", RegexOption.IGNORE_CASE), "")
            .replace(Regex("Tell the user that ", RegexOption.IGNORE_CASE), "")
            .replace(Regex("Tell the user ", RegexOption.IGNORE_CASE), "")

        return text.trim().takeIf { it.isNotEmpty() }
    }

    fun cancel() {
        currentJob?.cancel()
        StateManager.clearStreamingText()
        StateManager.setState(BabyBotState.IDLE)
        // A user-initiated stop means "abandon what you were doing". Two
        // pieces of state would otherwise make the NEXT turn resume the
        // stopped task as if nothing happened (observed 2026-06-12: stop
        // pressed, new prompt sent, model continued the stopped task):
        //  1. The live plan - <<plan_state>> injection tells the next
        //     turn "N steps remaining" and the model dutifully continues
        //     them. Clearing it here uses the public StateManager API;
        //     the Continue/Plan machinery itself is untouched.
        //  2. Ambiguity - the stopped user message sits in history right
        //     before the new one with no assistant reply between them.
        //     The one-shot flag below injects a single clarifying line
        //     into the next turn's system context.
        if (StateManager.plan.value.isNotEmpty()) {
            StateManager.setPlan(emptyList())
            Log.d(TAG, "cancel(): cleared live plan (user stop = abandon task)")
        }
        lastTurnWasCancelled = true
    }

    /**
     * One-shot: set by cancel(), consumed by the next prompt build.
     * Volatile because cancel() comes from the UI thread while the
     * prompt builds on the worker.
     */
    @Volatile
    private var lastTurnWasCancelled = false

    // ---- Reasoning-marker leak cleanup ----
    //
    // Several local models leak template tokens into the final assistant
    // text instead of stripping them at the tokenizer layer. Observed in
    // the wild:
    //   - Gemma 4 9B on Ollama:  "<|channel>thought\n<channel|>\n\n..."
    //   - GPT-OSS harmony:       "<|channel|>analysis<|message|>..."
    //   - DeepSeek R1 distill:   "<think>long internal reasoning</think>"
    //   - ChatML leftovers:      "<|im_start|>assistant<|im_end|>"
    //   - Gemma native:          "<start_of_turn>model<end_of_turn>"
    //
    // The patterns vary slightly per model and per quant - some have
    // proper "<|word|>" tokens, others mangle the pipes ("<|word>",
    // "<word|>") because the tokenizer partially decoded them. We strip
    // all variants defensively.
    //
    // Matches bracket-pipe-word-pipe-bracket. Two-tier approach to balance
    // catching leaks vs. not eating user content:
    //
    //  - Distinctive compound markers (im_start, start_of_turn, etc) are
    //    unlikely to ever appear in user prose - pipes are optional.
    //  - Ambiguous English-word markers (channel, thought, start, end...)
    //    require AT LEAST ONE pipe. Otherwise a bare "<channel>" in a
    //    user's HTML/CSS example would be stripped, which would be wrong.
    private val reasoningTokenRegex = Regex(
        // Distinctive compounds - any pipe configuration including none
        "<\\|?(im_start|im_end|start_of_turn|end_of_turn|return_value)\\|?>" +
        "|" +
        // Ambiguous words - need pipe on opening side (with optional closing pipe)
        "<\\|(channel|thought|analysis|final|message|start|end|return)\\|?>" +
        "|" +
        // Or pipe on closing side (no opening pipe)
        "<(channel|thought|analysis|final|message|start|end|return)\\|>",
        RegexOption.IGNORE_CASE
    )

    // <think>CONTENT</think> blocks - the WHOLE block including content is
    // stripped because users don't want to see model internal reasoning.
    // DOT_MATCHES_ALL lets ".*?" cross newlines (thinking blocks are
    // usually multi-line).
    private val thinkBlockRegex = Regex(
        "<think>.*?</think>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    // After stripping bracketed tokens, the channel NAMES sometimes remain
    // as bare words at the very start of the text (e.g. "thought\n\n...").
    // Strip those if they're the only thing on their line, anchored at
    // start so we don't eat the word "thought" mid-prose.
    private val leadingChannelNameRegex = Regex(
        "\\A\\s*(channel|thought|analysis|final|message)\\s*\\n",
        RegexOption.IGNORE_CASE
    )

    // the note that stands for a drawing in the history, copied by the model
    private val drawingNoteRegex = Regex("\\[\\s*(An animated|A living) drawing was shown to the user here[^\\]]*\\]?", RegexOption.IGNORE_CASE)

    /**
     * Strip reasoning-template-token leaks from raw assistant text.
     * Format-agnostic - handles Gemma 4, GPT-OSS, DeepSeek R1, ChatML,
     * and Gemma-native template fragments. Conservative: only strips
     * KNOWN marker words, never generic XML/HTML.
     */
    private fun stripReasoningMarkerLeaks(raw: String): String {
        if (raw.isEmpty()) return raw
        var s = raw
        // Order matters: think-blocks first so we remove their content
        // BEFORE the bracketed-token regex matches the </think> end tag
        // as a standalone marker.
        s = thinkBlockRegex.replace(s, "")
        s = reasoningTokenRegex.replace(s, "")
        s = drawingNoteRegex.replace(s, "")
        // Strip leading bare channel name (after bracket-tokens already
        // removed - this catches the "thought\n" residue).
        s = leadingChannelNameRegex.replace(s, "")
        // Trim leftover whitespace/newlines that the strips left behind
        // at the start. Don't trim end - mood tags live there and the
        // moodTagRegex handles its own trailing-whitespace tolerance.
        return s.trimStart()
    }

    // Pulls a [mood:X] tag from anywhere in the response, returns
    // (cleanText, mood). The OLD regex required the tag at the VERY END
    // of the response (\s*$ anchor), which broke whenever the model added
    // anything after the tag - a trailing period, an extra sentence, a
    // line break followed by another note. When the regex didn't match,
    // mood defaulted to NEUTRAL AND the literal "[mood:angry]" text
    // remained in the user-facing bubble. Both symptoms one root cause.
    //
    // New regex matches the tag anywhere in the response, tolerates
    // whitespace inside the brackets ([ mood : angry ]), case-insensitive
    // on the mood name. Multiple matches: last one wins (most-recent
    // model intent). Strip-all: cleanText never carries a tag fragment.
    private val moodTagRegex = Regex(
        """\[\s*mood\s*:\s*([a-zA-Z]+)\s*\]""",
        RegexOption.IGNORE_CASE
    )

    private fun extractMoodTag(raw: String): Pair<String, baby.bot.app.model.Mood?> {
        val matches = moodTagRegex.findAll(raw).toList()
        if (matches.isEmpty()) return raw.trim() to null
        // Last match wins - if the model emitted "[mood:happy] ... [mood:angry]"
        // (which it shouldn't but might during long multi-paragraph replies),
        // the most-recent mood is the model's actual emotional landing.
        val moodName = matches.last().groupValues[1]
        val mood = baby.bot.app.model.Mood.parse(moodName)
        val cleanText = raw.replace(moodTagRegex, "").trim()
        return cleanText to mood
    }

    // Mechanical effect trigger based on tool name + raw result text.
    // Currently wired for weather; easy to extend as more tools want visuals.
    // Mechanical effect trigger based on tool name + raw result text.
    // Currently wired for weather; easy to extend as more tools want visuals.
    private fun matchesAny(text: String, phrases: List<String>): Boolean {
        // Scan for any phrase present, but reject if preceded by "no " or
        // "not " in the same sentence (catches "no rain expected" etc).
        for (phrase in phrases) {
            val idx = text.indexOf(phrase)
            if (idx < 0) continue
            val before = text.substring(maxOf(0, idx - 8), idx)
            if (before.contains("no ") || before.contains("not ")) continue
            return true
        }
        return false
    }

    private fun maybeTriggerToolEffect(
        ctx: Context,
        toolName: String,
        resultText: String
    ) {
        val text = resultText.lowercase()
        when (toolName) {
            "get_weather" -> {
                // Match against the natural-language condition strings wttr.in
                // returns. Naive substring matching breaks here because:
                //   - "no rain" contains "rain"
                //   - "rainfall: 0mm" contains "rain" but isn't actively raining
                //   - "partly cloudy" should be CLOUDY not RAIN even if elsewhere
                //     in the text the word "rain" appears in a forecast section
                //
                // Scope limit: only classify against the CURRENT-conditions
                // portion of the output, not the 3-day forecast tail. The
                // weather tool formats its result as:
                //   "Weather in X: <current desc>, ...°C ... Forecast - Today: ..."
                // If today is cloudy but tomorrow's forecast says "Light rain",
                // the substring "light rain" appears in the result and we'd
                // wrongly trigger RAIN for the current animation. Splitting on
                // "forecast" (case-insensitive, since we already lowercased)
                // keeps the classifier focused on right-now conditions.
                //
                // Strategy: detect active precipitation phrases first (anchored
                // to known wttr.in condition vocabulary), fall back to cloudy
                // when nothing precipitating is active, then sun/clear last.
                val current = text.substringBefore("forecast")
                val effect = when {
                    matchesAny(current, listOf("thunderstorm", "thundery", "thunder shower")) ->
                        baby.bot.app.model.ScreenEffect.THUNDER
                    matchesAny(current, listOf(
                        "heavy rain", "light rain", "moderate rain", "patchy rain",
                        "rain shower", "drizzle", "raining"
                    )) -> baby.bot.app.model.ScreenEffect.RAIN
                    matchesAny(current, listOf(
                        "snow", "sleet", "blizzard", "snowing", "snow shower"
                    )) && !current.contains("no snow") ->
                        baby.bot.app.model.ScreenEffect.SNOW
                    // Partly/mostly cloudy = mostly sunny visually. Render
                    // SUN to convey "good weather with some clouds about"
                    // rather than the bleaker full-overcast look. Checked
                    // BEFORE the cloudy-fallback so "partly cloudy" doesn't
                    // get caught by the substring match on "cloudy".
                    matchesAny(current, listOf("partly cloudy", "mostly cloudy")) ->
                        baby.bot.app.model.ScreenEffect.SUN
                    matchesAny(current, listOf(
                        "cloudy", "overcast",
                        "fog", "mist", "haze"
                    )) -> baby.bot.app.model.ScreenEffect.CLOUDY
                    matchesAny(current, listOf("sunny", "clear sky", "clear")) ->
                        baby.bot.app.model.ScreenEffect.SUN
                    else -> null
                }
                if (effect != null) {
                    StateManager.triggerEffect(ctx, effect, durationMs = 10_000L)
                }
            }
            "set_alarm", "set_timer" -> {
                // Small success sparkle when an alarm/timer is set
                StateManager.triggerEffect(ctx, baby.bot.app.model.ScreenEffect.SPARKLES, durationMs = 3_000L)
            }
        }
    }
}
