# Data handling in Agent Bridge 0.11.0

Maintainer: [shbhmrzd](https://github.com/shbhmrzd). Support is available through [GitHub Issues](https://github.com/shbhmrzd/agent-bridge-intellij/issues) or [shbhmrzd@gmail.com](mailto:shbhmrzd@gmail.com). This disclosure describes the plugin implementation. It is not a statement about the provider’s own retention or training policies.

## When you send a message

Agent Bridge constructs a prompt from your question, attached editor buffers, selected text, and any bounded automatic project context. Buffers may contain unsaved changes. Relative file paths and a partial project inventory can also be included.

The plugin passes that material to the installed provider CLI. That CLI may communicate with its provider or an enterprise endpoint. Its tools may read further project files. Provider contracts, settings, account type and organization policies determine subsequent processing and retention.

The context toggle governs what Agent Bridge attaches automatically. It is not a filesystem sandbox for the CLI, its hooks, managed settings or provider-controlled behavior.

When you select **Continue with context** after switching providers or models, the next question also sends recent completed user/assistant exchanges, including code in messages, to the selected provider. Transfer is limited to 12 exchanges / 48,000 text characters, with individual messages capped at 12,000 characters. Old attached-file snapshots and interrupted/failed exchanges are excluded. Resuming a saved chat uses the same completed-exchange limits and fresh editor context. Start fresh clears the active context but preserves the previous saved chat.

Retry or edit-and-resend starts a fresh provider session with the selected provider/model, current attachments and earlier completed exchanges. It replaces the latest local exchange once context is ready; its previous answer is excluded from the new prompt. Earlier messages and the chat name stay intact. It does not remove provider-side history or undo applied edits.

## Authentication

Agent Bridge delegates authentication to the installed CLI. It does not add a password/API-key/token-entry form, read saved credential files, or run its own Claude OAuth client. Codex sign-in uses the CLI’s account endpoints. Claude and Copilot sign-in use their installed binaries.

The plugin processes login status and temporary browser URLs/device codes needed to complete the flow. They are not written to chat history or plugin settings. A device code is copied only when you click its copy action. The CLI owns credential storage and refresh.

## Storage and services

The reviewed source contains no plugin-operated backend or analytics service. It stores the selected provider, model ID, executable path and sign-in mode in IDE settings. Conversation messages, titles, provider/model labels, timestamps and completion status are saved automatically as unencrypted local JSON in the IDE configuration directory under `agent-bridge/conversations/<project-path-hash>/`. These files can contain code or sensitive material that appears in messages. They are outside the source repository and scoped to the IDE profile and project path. The plugin does not sync them to a backend.

Saved chats exclude separate editor-buffer attachments, structured edit payloads, native CLI session IDs and authentication-flow data. Explicitly pasted credentials or sensitive text in a message would still be saved as message content. Questions save on send; responses save on completion, Stop or normal closure. An IDE/process crash may lose an in-progress response.

Up to 100 chats are retained per project. Each chat keeps the latest 100 exchanges within 2,000,000 text characters; older exchanges are omitted with a notice. The chat view initially shows the latest 15 exchanges, with page controls to browse all retained messages. Searching names and messages happens locally without sending the query or transcript to a provider. A full archive refuses new saves and shows an error until space is freed. Unreadable files are preserved for recovery or explicit deletion. Temporary files use owner-only permissions where the filesystem supports them.

This does not mean nothing is logged or stored elsewhere: the IDE, operating system, CLI and provider can maintain their own logs, sessions and histories. Closing a popup or starting a new chat preserves saved chats. **Saved chats → Delete** removes that local conversation after confirmation; it does not delete provider history, operating-system backups or other external copies.

Codex model discovery can start a short-lived CLI process to request model metadata. It sends no model prompt or coding-thread request. Authentication/status checks likewise use their provider-specific flows rather than a coding prompt.

## Applying changes

The current conversational integration uses provider read/plan modes and does not authorize direct agent writes through its permission handlers. Suggested replacements are validated and shown for explicit diff review. Applying writes editor buffers through an undoable IntelliJ command. Files are not automatically saved by the apply operation.

## Controls available to you

Choose the provider and model, disable automatic project context, remove explicit attachments, stop a request, decline an edit, or close a chat. Only send code you are authorized to share. Use provider documentation for account deletion, history retention and organization data-policy settings.

## Support

Use [GitHub Issues](https://github.com/shbhmrzd/agent-bridge-intellij/issues) for sanitized public reports. For email support, contact [shbhmrzd@gmail.com](mailto:shbhmrzd@gmail.com). Never request authentication tokens, one-time codes, private CLI credential files or full unredacted project archives in a support issue.
