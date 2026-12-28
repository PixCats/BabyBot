package baby.bot.app.tools.builtin

import android.content.Context
import baby.bot.app.tools.Tool
import baby.bot.app.tools.schema
import baby.bot.app.tools.stringArg
import baby.bot.app.utils.BabyBotFiles
import com.google.gson.JsonObject

/**
 * Tool: create a directory under Downloads/BabyBot/.
 *
 * Use cases:
 *   - Scaffolding a project structure before adding files
 *   - User asks for an empty folder ("make me a folder called 'notes'")
 *   - Setting up directory hierarchy upfront so subsequent create_file
 *     calls can place files in clean locations
 *
 * Note: create_file ALSO auto-creates any directories specified in its
 * 'directory' parameter, so calling this beforehand is only needed when
 * you want a folder to exist independently of any specific file. For
 * example "make a project folder with src/ and tests/ subfolders" - you
 * might call create_directory three times (project, project/src,
 * project/tests) to set up the skeleton.
 *
 * The directory is created with parent dirs as needed (mkdir -p style).
 * On Android 10+ a small hidden .placeholder file is dropped inside the
 * new directory so the system file index sees the empty folder.
 */
class CreateDirectoryTool : Tool {
    override val name = "create_directory"
    override val description =
        "Create a subfolder under the user's Downloads/BabyBot/ directory on their phone. " +
            "Use when scaffolding a project structure or when the user explicitly asks " +
            "for a folder to exist. Parent folders are created automatically (mkdir -p). " +
            "Idempotent: succeeds silently if the folder already exists. " +
            "You DON'T need to call this before create_file with a 'directory' parameter - " +
            "create_file auto-creates any needed folders. Use this only for explicitly " +
            "empty folders or to set up structure ahead of time."

    override val parameters: JsonObject = schema {
        stringParam(
            "path",
            "Relative path of the directory to create under Downloads/BabyBot/. " +
                "Examples: 'notes' creates Downloads/BabyBot/notes/; 'myproject/src' creates " +
                "Downloads/BabyBot/myproject/src/ (plus the parent 'myproject' if it doesn't " +
                "exist). Use forward slashes for separators. No leading slash, no '..' " +
                "segments, no absolute paths.",
            required = true
        )
    }

    override suspend fun execute(ctx: Context, args: JsonObject): String {
        val path = args.stringArg("path")
            ?: return "ERROR: missing 'path'"

        return when (val result = BabyBotFiles.createDirectory(ctx, path)) {
            is BabyBotFiles.DirectoryResult.Success -> {
                if (result.alreadyExisted) {
                    "Directory '${result.path}' already exists under Downloads/BabyBot/ - " +
                        "no changes made. You can write files into it with create_file " +
                        "using directory='${result.path}'."
                } else {
                    "Created directory '${result.path}' under Downloads/BabyBot/. " +
                        "Write files into it with create_file using directory='${result.path}'."
                }
            }
            is BabyBotFiles.DirectoryResult.Failure -> "ERROR: ${result.reason}"
        }
    }
}
