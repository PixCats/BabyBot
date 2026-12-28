package baby.bot.app.tools

import baby.bot.app.managers.DrawSettings
import baby.bot.app.managers.StateManager
import baby.bot.app.model.canMakeImages
import baby.bot.app.tools.builtin.*

object ToolRegistry {

    private val tools: Map<String, Tool> by lazy {
        listOf<Tool>(
            // Planner (silent - tool calls don't render as chat bubbles)
            MakePlanTool(),
            UpdatePlanStepTool(),

            // Info (no confirmation)
            GetCurrentTimeTool(),
            GetBatteryLevelTool(),
            GetClipboardTool(),
            GetCurrentLocationTool(),

            // Actions (no confirmation)
            SetClipboardTool(),
            OpenAppTool(),
            // WebSearchTool removed - SearchTool() and ResearchTopicTool() supersede it
            SearchTool(),
            ResearchTopicTool(),
            WebFetchTool(),
            RecallSearchTool(),
            NavigateToTool(),
            SetAlarmTool(),
            SetTimerTool(),
            TakePhotoTool(),
            GetWeatherTool(),
            LookupContactTool(),
            CreateFileTool(),
            ConvertDocumentTool(),
            // PDF tools - READ ONLY surface (2026-06-15).
            //
            // Anything that MODIFIES a PDF (edit text,
            // extract logo, compose stamps, merge) is being moved out
            // of the AI tool surface and into the future PDF editor
            // screen where the user does it directly. Reason: text
            // edit + logo extract were unreliable when driven by the
            // model (subset fonts blocked find-and-replace; logo
            // coordinates the model had to guess); direct manipulation
            // by the user in an editor UI sidesteps all of that.
            //
            // The engine classes (PdfTextEditor, PdfVectorExtractor,
            // PdfComposer) remain on disk under utils/fileformats/
            // and will be called directly from the editor screen.
            // PdfInspectTool stays as the model-callable read surface
            // so the model can still answer "what's in this PDF" /
            // "summarise this invoice" / etc.
            //
            // The merge_pdfs, pdf_edit, pdf_extract_logo and pdf_compose
            // classes still exist in tools/builtin/ - simply
            // unregistered here. To bring them back, add the
            // constructor call to this list.
            ExtractPdfImagesTool(),  // read - extract embedded raster images
            PdfPagesTool(),          // read - render a page as raster
            CreateDirectoryTool(),
            ListFilesTool(),
            ReadFileTool(),
            EditFileTool(),
            VolumeTool(),

            // Accessibility-API-based tools (ReadScreenTool, TapTool,
            // TypeTextTool, ScrollTool, UiBatchTool) were removed
            // 2026-06-15 after Google Play rejected the app under the
            // new (2026) policy banning AccessibilityService for AI
            // agent-style autonomous actions. The classes lived in
            // AccessibilityTools.kt which has been deleted. If
            // device-control comes back, it'll be via Android Auto's
            // Car App Library or another sanctioned API surface.

            // Image memory (no confirmation for save/list/compare;
            // forget requires confirmation because it's destructive)
            RememberImageTool(),
            RememberImagesTool(),
            ListImageMemoriesTool(),
            CompareImageTool(),
            FindMatchingMemoryTool(),
            DebugDescribeSavedImageTool(),

            // Photo metadata - reads EXIF from user-attached images.
            // Cheap and instant (no network), often answers "where was
            // this taken" type questions without needing to image-search.
            GetPhotoMetadataTool(),

            // Image clues (Pass 3) - on-device ML Kit text recognition +
            // image labeling. Surfaces visible text (signs, storefronts,
            // banners) and object labels. Critical for small models that
            // can't reliably OCR images themselves. Designed to be called
            // right after get_photo_metadata.
            GetImageCluesTool(),

            // Web image match - phash-based visual lookup against image
            // URLs from a fresh (or cached) web search. Network-heavy
            // but bounded by early-exit on strong match. Use after EXIF
            // didn't answer, or when visual identification is needed.
            FindImageMatchOnlineTool(),

            // Image generation (creates a new image from a prompt;
            // only works on backends with image-gen support, see
            // GenerateImageTool for the per-backend behaviour).
            // 2026-11 (D2): ACTIVE backend only, never a saved one.
            GenerateImageTool(),

            // BabyDraw engine - the model writes a scene (JSON, or SVG),
            // the phone renders it on the GPU to JPG/PNG/WebP at any
            // resolution. Registered for ALL models: no image backend,
            // no key, no network. edit_drawing patches a stored drawing
            // by node id; inspect_drawing shows its ids/boxes. Also the
            // fallback generate_image points to when no backend is saved.
            DrawTool(),
            EditDrawingTool(),
            InspectDrawingTool(),
            // draw_catalog: full registry specs on demand (the draw
            // description only lists names); reference: find / measure /
            // compare / trace reference images as numbers.
            DrawCatalogTool(),
            ReferenceTool(),
            // Living drawings: one number per pixel stamped once, then only a
            // colour list changes. Moves in the chat, works below Android 13.
            LivingDrawTool(),
            // The AI writes the drawing program itself (JavaScript canvas) and it runs
            // in a sealed page: no network, no files, stopped when it hangs.
            CodeDrawTool(),
            DrawRefTool(),

            // Video generation (creates a short clip from a prompt).
            // Registered for ALL models, but (2026-11, decision D2) it
            // renders ONLY on the ACTIVE backend when that backend is
            // video-capable (Gemini/Veo, OpenAI/Sora) - it never borrows
            // another saved backend, so there are no surprise API costs.
            // See GenerateVideoTool for the message the model gets.
            GenerateVideoTool(),

            // Map display — generates an OpenStreetMap image for a location.
            // The model calls this when the user asks to see a map.
            ShowMapTool(),

            // Email template inspection - read-only discovery so the
            // model can see which {{placeholders}} a template requires
            // BEFORE calling send_email. Bypasses the read_file path
            // restriction (read_file can't see /Downloads/BabyBot/
            // templates/).
            DescribeEmailTemplateTool(),

            // Inbox access (IMAP) - list and read are read-only with
            // peek semantics (never mark messages read); reply handles
            // threading + the X-BabyBot-Auto loop-prevention marker.
            ListInboxTool(),
            ReadEmailTool(),
            ReplyEmailTool(),

            // Destructive (require confirmation)
            MakeCallTool(),
            SendSmsTool(),
            SendEmailTool(),
            DeleteFileTool(),
            ForgetImageTool()
        ).associateBy { it.name }
    }

    // BabyDraw family: only on Android 13+ and when Settings > Image
    // creation allows on-device drawing. generate_image: only when the
    // setting allows it, and (in Auto) only when the ACTIVE backend can
    // actually make images - otherwise models reach for draw instead.
    private val DRAW_FAMILY = setOf("draw", "edit_drawing", "inspect_drawing", "draw_catalog", "reference")

    private fun visible(t: Tool): Boolean = when {
        t.name in DRAW_FAMILY -> DrawSettings.drawAllowed()
        t.name == "draw_living" || t.name == "draw_code" || t.name == "draw_ref" -> DrawSettings.livingAllowed()
        t.name == "generate_image" -> DrawSettings.generateAllowed() &&
            (StateManager.activeBackend.value?.canMakeImages == true || !DrawSettings.drawAllowed())
        else -> true
    }

    fun all(): List<Tool> = tools.values.filter { visible(it) }
    fun find(name: String): Tool? = tools[name]
}