package dev.agentbridge;

import com.intellij.ide.util.PropertiesComponent;
import com.intellij.mock.MockApplication;
import com.intellij.mock.MockProject;
import com.intellij.openapi.application.AsyncExecutionService;
import com.intellij.openapi.application.impl.AsyncExecutionServiceImpl;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.impl.CoreProgressManager;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;

/** Exercises the real ChatPanel lifecycle, background reads, provider fixture, and persistence queue. */
public final class ChatPersistenceTest {
    private static int passed;
    private static void check(boolean result, String label) {
        if (!result) throw new AssertionError(label); passed++; System.out.println("PASS " + label);
    }
    private static void edt(Runnable action) throws Exception { SwingUtilities.invokeAndWait(action); }
    private static void until(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            boolean[] done = {false}; edt(() -> done[0] = condition.getAsBoolean());
            if (done[0]) return; Thread.sleep(20);
        }
        throw new AssertionError("Chat operation did not finish within 15 seconds");
    }
    private static void resume(ChatPanel panel, ConversationArchive archive, String id) throws Exception {
        var ownerField = ChatPanel.class.getDeclaredField("savedOwner"); ownerField.setAccessible(true);
        var chat = archive.resume(id, ownerField.get(panel)).get(10, TimeUnit.SECONDS);
        var resume = ChatPanel.class.getDeclaredMethod("resume", ConversationStore.Chat.class); resume.setAccessible(true);
        edt(() -> { try { resume.invoke(panel, chat); } catch (ReflectiveOperationException error) { throw new RuntimeException(error); } });
    }
    public static void main(String[] args) throws Exception {
        int exit = 0; var lifetime = Disposer.newDisposable();
        Path root = Files.createTempDirectory("agent-bridge-panel-test-");
        System.setProperty("idea.config.path", root.resolve("ide-config").toString());
        var store = new ConversationStore(root.resolve("saved"));
        var archive = new ConversationArchive(store);
        ChatPanel[] panels = new ChatPanel[2];
        try {
            var application = MockApplication.setUp(lifetime);
            application.registerService(AsyncExecutionService.class, new AsyncExecutionServiceImpl());
            application.registerService(ProgressManager.class, new CoreProgressManager());
            application.getExtensionArea().registerExtensionPoint("com.intellij.documentWriteAccessGuard",
                "com.intellij.openapi.editor.impl.DocumentWriteAccessGuard", com.intellij.openapi.extensions.ExtensionPoint.Kind.INTERFACE, false);
            application.registerService(com.intellij.openapi.fileEditor.FileDocumentManager.class,
                new com.intellij.mock.MockFileDocumentManagerImpl(com.intellij.openapi.util.Key.create("retry-test-document"), com.intellij.openapi.editor.impl.DocumentImpl::new));
            var commands = new com.intellij.openapi.command.impl.CoreCommandProcessor();
            application.registerService(com.intellij.openapi.command.CommandProcessor.class, commands);
            // Canonical-root lookup only; the actual buffer below is a real IntelliJ Document.
            var local = new TestLocalFiles();
            var localField = com.intellij.openapi.vfs.LocalFileSystem.class.getDeclaredField("ourInstance"); localField.setAccessible(true); localField.set(null, local);
            var properties = new TestProperties();
            properties.setValue("agentBridge.executable.claude", Path.of(args[0]).toAbsolutePath().toString());
            properties.setValue("agentBridge.model.claude", "fixture-model");
            application.registerService(PropertiesComponent.class, properties);
            var project = new MockProject(application.getPicoContainer(), lifetime) {
                @Override public String getBasePath() { return root.toString(); }
                @Override public String getName() { return "Persistence fixture"; }
            };
            edt(() -> {
                panels[0] = new ChatPanel(project, null, archive, () -> null);
                var view = (ChatSurface)panels[0].component(); view.projectContext.setSelected(false);
                view.composer.setText("Persist this question"); view.send.doClick();
            });
            var view = (ChatSurface)panels[0].component();
            until(() -> view.status.getText().startsWith("Done") && view.savedState.getText().startsWith("Saved ·"));
            String id = archive.list().get(10, TimeUnit.SECONDS).getFirst().id();
            check(store.read(id).turns().getFirst().status() == ConversationStore.Status.COMPLETED, "chat Send automatically saves the completed exchange");
            edt(() -> view.fresh.doClick());
            check(store.exists(id), "New chat preserves the previous saved conversation");
            edt(() -> check(view.transcript.getComponentCount() == 0, "New chat clears the current transcript"));
            resume(panels[0], archive, id);
            edt(() -> {
                check(view.transcript.getComponentCount() == 2 && view.provider.getSelectedItem() == AgentSession.Provider.Claude,
                    "resume restores messages and provider into the real chat controller");
                view.composer.setText("Follow up"); view.send.doClick();
            });
            until(() -> view.status.getText().startsWith("Done") && view.savedState.getText().startsWith("Saved ·"));
            check(store.read(id).turns().size() == 2 && store.read(id).title().equals("Persist this question"), "resumed follow-up appends to the original saved conversation");
            edt(() -> { view.composer.setText("fixture-slow"); view.send.doClick(); });
            until(() -> view.transcript.getComponentCount() == 6 && ((ChatSurface.Card)view.transcript.getComponent(5)).source.length() > 0);
            edt(() -> {
                check(!view.saved.isEnabled() && !view.fresh.isEnabled(), "history and new-chat actions are disabled during generation");
                view.stop.doClick();
            });
            until(() -> view.savedState.getText().startsWith("Saved ·"));
            archive.list().get(10, TimeUnit.SECONDS);
            check(store.read(id).turns().getLast().status() == ConversationStore.Status.INTERRUPTED
                && store.read(id).turns().getLast().assistant().contains("Claude fixture reply"), "Stop saves partial text as interrupted");
            edt(() -> { view.composer.setText("fixture-failure"); view.send.doClick(); });
            until(() -> view.status.getText().startsWith("Request failed") && view.savedState.getText().startsWith("Saved ·"));
            archive.list().get(10, TimeUnit.SECONDS);
            check(store.read(id).turns().getLast().status() == ConversationStore.Status.FAILED, "provider failure is persisted as failed instead of completed");
            edt(() -> { view.composer.setText("fixture-slow"); view.send.doClick(); });
            until(() -> view.transcript.getComponentCount() == 10 && ((ChatSurface.Card)view.transcript.getComponent(9)).source.length() > 0);
            edt(() -> { Disposer.dispose(panels[0]); panels[0] = null; });
            archive.list().get(10, TimeUnit.SECONDS);
            check(store.read(id).turns().getLast().status() == ConversationStore.Status.INTERRUPTED, "closing a chat saves interrupted state and releases its session");
            edt(() -> panels[1] = new ChatPanel(project, null, archive, () -> null));
            resume(panels[1], archive, id);
            var historyField = ChatPanel.class.getDeclaredField("history"); historyField.setAccessible(true);
            edt(() -> {
                try { check(((ConversationHistory)historyField.get(panels[1])).forSession(true).turns().size() == 2,
                    "recreated panel restores only the two successful exchanges into provider context"); }
                catch (IllegalAccessException error) { throw new RuntimeException(error); }
            });
            edt(() -> { Disposer.dispose(panels[1]); panels[1] = null; });
            Path config = Path.of(com.intellij.openapi.application.PathManager.getConfigPath());
            check(config.startsWith(root), "project-service persistence uses an isolated test IDE profile");
            var service = new ProjectConversations(project);
            var serviceStore = new ConversationStore(ConversationStore.projectDirectory(config, root.toString()));
            edt(() -> {
                panels[1] = new ChatPanel(project, null, service.archive, () -> null); panels[1].track(service);
                var closingView = (ChatSurface)panels[1].component(); closingView.projectContext.setSelected(false);
                closingView.composer.setText("fixture-slow"); closingView.send.doClick();
            });
            var closingView = (ChatSurface)panels[1].component();
            until(() -> closingView.transcript.getComponentCount() == 2 && ((ChatSurface.Card)closingView.transcript.getComponent(1)).source.length() > 0);
            edt(service::dispose); panels[1] = null;
            var closedChat = serviceStore.read(serviceStore.list().getFirst().id());
            check(closedChat.turns().getFirst().status() == ConversationStore.Status.INTERRUPTED
                && closedChat.turns().getFirst().assistant().contains("Claude fixture reply"),
                "service-first project disposal closes panels and drains their final response save");
            for (var provider : AgentSession.Provider.values()) {
                properties.setValue("agentBridge.provider", provider.name());
                properties.setValue("agentBridge.executable." + provider.name().toLowerCase(Locale.ROOT), Path.of(args[0]).toAbsolutePath().toString());
                properties.setValue("agentBridge.model." + provider.name().toLowerCase(Locale.ROOT), "fixture-model");
                var earlier = new ConversationStore.Turn(UUID.randomUUID().toString(), provider.name(), "fixture-model", "Earlier retained question", "Earlier answer", ConversationStore.Status.COMPLETED);
                var ignored = new ConversationStore.Turn(UUID.randomUUID().toString(), provider.name(), "fixture-model", "Failed ignored question", "Partial answer", ConversationStore.Status.FAILED);
                var latest = new ConversationStore.Turn(UUID.randomUUID().toString(), provider.name(), "fixture-model", "Question to revise", "Answer being replaced", ConversationStore.Status.COMPLETED);
                var original = new ConversationStore.Chat(1, UUID.randomUUID().toString(), "Keep this title", 1, List.of(earlier, ignored, latest), false);
                store.create(original);
                edt(() -> panels[0] = new ChatPanel(project, null, archive, () -> null));
                resume(panels[0], archive, original.id());
                var revising = (ChatSurface)panels[0].component();
                edt(() -> revising.projectContext.setSelected(false));
                Path expected = root.resolve("fixture-expectation.json");
                expectation(expected, "Question to revise", false, false);
                var document = new com.intellij.openapi.editor.impl.DocumentImpl("First unsaved buffer");
                var file = new com.intellij.testFramework.LightVirtualFile("Buffer.txt", com.intellij.openapi.fileTypes.PlainTextFileType.INSTANCE, "Disk contents") {
                    @Override public boolean isInLocalFileSystem() { return true; }
                    @Override public String getPath() { return root.resolve("Buffer.txt").toString(); }
                    @Override public String getCanonicalPath() { return getPath(); }
                    @Override public long getLength() { return "Disk contents".length(); }
                };
                var attachments = pinned(panels[0]);
                edt(() -> attachments.put(file, document));
                expectBuffer(expected, "First unsaved buffer");
                edt(() -> { revising.retry.doClick(); check(!revising.retry.isEnabled() && !revising.edit.isEnabled(), provider + " prevents overlapping retries during preparation"); });
                until(() -> revising.status.getText().startsWith("Done") && revising.savedState.getText().startsWith("Saved ·"));
                var retried = store.read(original.id());
                check(retried.turns().size() == 3 && !retried.turns().getLast().id().equals(latest.id())
                    && retried.turns().subList(0, 2).equals(original.turns().subList(0, 2)) && retried.title().equals("Keep this title"),
                    provider + " retry replaces only the latest exchange with a fresh native session and correct earlier context");
                edt(() -> commands.runUndoTransparentAction(() -> document.setText("Updated unsaved buffer")));
                expectBuffer(expected, "Updated unsaved buffer");
                edt(() -> revising.retry.doClick());
                until(() -> revising.status.getText().startsWith("Done") && revising.savedState.getText().startsWith("Saved ·"));
                check(store.read(original.id()).turns().size() == 3, provider + " repeated retry neither appends duplicates nor resumes the superseded native session");
                check(store.read(original.id()).turns().stream().noneMatch(t -> t.assistant().contains("unsaved buffer")), provider + " retry captures changed unsaved buffers without storing attached file contents");
                edt(attachments::clear);
                var beforeEdit = store.read(original.id());
                edt(() -> {
                    revising.composer.setText("Unsent draft"); revising.retry.doClick(); revising.edit.doClick();
                    check(revising.composer.getText().equals("Unsent draft") && revising.send.getText().equals("Send"), provider + " revision actions preserve an unrelated unsent draft");
                    revising.composer.setText(""); revising.edit.doClick();
                    check(revising.composer.getText().equals("Question to revise") && revising.send.getText().equals("Resend"), provider + " Edit latest loads the question and clearly marks replacement mode");
                    revising.composer.setText("Cancelled revision"); revising.cancelEdit.doClick();
                });
                check(store.read(original.id()).equals(beforeEdit), provider + " cancelling an edit leaves the saved exchange unchanged");
                edt(() -> { revising.edit.doClick(); revising.composer.setText("x".repeat(16001)); revising.send.doClick(); });
                check(store.read(original.id()).equals(beforeEdit), provider + " an invalid revised question does not replace the original");
                expectation(expected, "Edited question", false, false);
                edt(() -> { revising.composer.setText("Edited question"); revising.send.doClick(); });
                until(() -> revising.status.getText().startsWith("Done") && revising.savedState.getText().startsWith("Saved ·"));
                check(store.read(original.id()).turns().size() == 3 && store.read(original.id()).turns().getLast().user().equals("Edited question"),
                    provider + " edit-and-resend persists the revised question in the same saved chat");
                var beforeContextFailure = store.read(original.id());
                var pinned = pinned(panels[0]);
                edt(() -> {
                    pinned.put(new com.intellij.testFramework.LightVirtualFile("unavailable.txt", com.intellij.openapi.fileTypes.PlainTextFileType.INSTANCE, "old buffer"),
                        new com.intellij.openapi.editor.impl.DocumentImpl("old buffer"));
                    revising.edit.doClick(); revising.composer.setText("Draft with unavailable context"); revising.send.doClick();
                });
                until(() -> revising.status.getText().startsWith("Could not prepare context"));
                check(store.read(original.id()).equals(beforeContextFailure), provider + " unavailable file context leaves the old exchange intact");
                edt(() -> {
                    check(revising.composer.getText().equals("Draft with unavailable context") && revising.send.getText().equals("Resend"),
                        provider + " a context error preserves the revised draft for correction");
                    pinned.clear(); revising.cancelEdit.doClick();
                });
                var beforeCancel = store.read(original.id());
                edt(() -> { revising.retry.doClick(); revising.stop.doClick(); });
                archive.list().get(10, TimeUnit.SECONDS);
                edt(() -> check(revising.status.getText().startsWith("Stopped"), provider + " stopping during preparation ignores its late callback"));
                check(store.read(original.id()).equals(beforeCancel), provider + " Stop during retry preparation preserves the original exchange");
                expectation(expected, "Edited question", true, false);
                edt(() -> revising.retry.doClick());
                until(() -> revising.status.getText().startsWith("Request failed") && revising.savedState.getText().startsWith("Saved ·"));
                check(store.read(original.id()).turns().getLast().status() == ConversationStore.Status.FAILED, provider + " a failed retry is saved as failed");
                expectation(expected, "Edited question", false, false);
                edt(() -> revising.retry.doClick());
                until(() -> revising.status.getText().startsWith("Done") && revising.savedState.getText().startsWith("Saved ·"));
                check(store.read(original.id()).turns().getLast().status() == ConversationStore.Status.COMPLETED, provider + " retry recovers from provider failure");
                expectation(expected, "Edited question", false, true);
                java.awt.Component previousAnswer = revising.transcript.getComponent(5);
                edt(() -> revising.retry.doClick());
                until(() -> revising.stop.isVisible() && revising.transcript.getComponent(5) != previousAnswer
                    && ((ChatSurface.Card)revising.transcript.getComponent(5)).source.length() > 0);
                edt(() -> revising.stop.doClick());
                until(() -> revising.savedState.getText().startsWith("Saved ·"));
                check(store.read(original.id()).turns().size() == 3 && store.read(original.id()).turns().getLast().status() == ConversationStore.Status.INTERRUPTED,
                    provider + " Stop during retry saves the partial replacement and keeps the transcript length");
                expectation(expected, "Edited question", false, false);
                edt(() -> { Disposer.dispose(panels[0]); panels[0] = null; });
                edt(() -> panels[0] = new ChatPanel(project, null, archive, () -> null));
                resume(panels[0], archive, original.id());
                var reopened = (ChatSurface)panels[0].component();
                edt(() -> { reopened.projectContext.setSelected(false); reopened.retry.doClick(); });
                until(() -> reopened.status.getText().startsWith("Done") && reopened.savedState.getText().startsWith("Saved ·"));
                check(store.read(original.id()).turns().size() == 3, provider + " interrupted exchanges can be retried after closing and reopening the chat");
                edt(() -> { reopened.edit.doClick(); reopened.composer.setText("Draft for a new chat"); reopened.fresh.doClick(); });
                edt(() -> check(reopened.send.getText().equals("Send") && reopened.composer.getText().equals("Draft for a new chat") && !reopened.retry.isEnabled(),
                    provider + " New chat exits replacement mode and preserves the draft"));
                Files.delete(expected);
                edt(() -> { Disposer.dispose(panels[0]); panels[0] = null; });
            }
            edt(() -> {
                panels[0] = new ChatPanel(project, null, archive, () -> null);
                var first = (ChatSurface)panels[0].component(); first.projectContext.setSelected(false);
                first.composer.setText("Only question"); first.send.doClick();
            });
            var first = (ChatSurface)panels[0].component();
            until(() -> first.status.getText().startsWith("Done") && first.savedState.getText().startsWith("Saved ·"));
            String firstId = archive.list().get(10, TimeUnit.SECONDS).getFirst().id();
            Files.writeString(root.resolve("fixture-expectation.json"), Json.GSON.toJson(Map.of("request", "Only question", "history", List.of(), "files", List.of())));
            edt(() -> first.retry.doClick());
            until(() -> first.status.getText().startsWith("Done") && first.savedState.getText().startsWith("Saved ·"));
            check(store.read(firstId).turns().size() == 1, "retrying the very first exchange sends no previous conversation and keeps one exchange");
            Path damaged = root.resolve("saved/" + firstId + ".json"); Files.writeString(damaged, "{unreadable");
            edt(() -> first.retry.doClick());
            until(() -> first.status.getText().startsWith("Done") && first.savedState.getText().startsWith("Not saved:"));
            check(Files.readString(damaged).equals("{unreadable"), "retry reports storage failure and preserves an unreadable saved file exactly");
            Files.delete(root.resolve("fixture-expectation.json"));
            System.out.println("Passed " + passed + " chat persistence integration checks (real controller, mock IDE services, no paid model calls).");
        } catch (Throwable error) {
            error.printStackTrace(); exit = 1;
            edt(() -> { for (ChatPanel panel : panels) if (panel != null) {
                var failedView = (ChatSurface)panel.component();
                System.err.println("Controller state: " + failedView.status.getText() + " / " + failedView.savedState.getText());
                for (var card : failedView.transcript.getComponents()) for (var detail : ((ChatSurface.Card)card).metadata.getComponents())
                    if (detail instanceof javax.swing.JTextArea note) System.err.println(note.getText());
            } });
        }
        finally {
            edt(() -> { for (ChatPanel panel : panels) if (panel != null) Disposer.dispose(panel); });
            archive.close(); archive.awaitClosed(10); Disposer.dispose(lifetime);
            try (var paths = Files.walk(root)) { for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path); }
        }
        System.exit(exit);
    }
    private static void expectation(Path path, String request, boolean fail, boolean slow) throws Exception {
        Files.writeString(path, Json.GSON.toJson(Map.of("request", request, "history", List.of("Earlier retained question"),
            "files", List.of(), "fail", fail, "slow", slow)));
    }
    private static void expectBuffer(Path path, String text) throws Exception {
        Files.writeString(path, Json.GSON.toJson(Map.of("request", "Question to revise", "history", List.of("Earlier retained question"),
            "files", List.of(Map.of("path", "Buffer.txt", "text", text)))));
    }
    @SuppressWarnings("unchecked")
    private static Map<com.intellij.openapi.vfs.VirtualFile, com.intellij.openapi.editor.Document> pinned(ChatPanel panel) throws Exception {
        var field = ChatPanel.class.getDeclaredField("pinned"); field.setAccessible(true);
        return (Map<com.intellij.openapi.vfs.VirtualFile, com.intellij.openapi.editor.Document>)field.get(panel);
    }
    /** Only canonical-root lookup is expected; every other file-system operation must fail the test. */
    private static final class TestLocalFiles extends LocalFileSystem {
        public String getProtocol() { return "file"; }
        // Abstract on 2024.3, removal-marked on 2026.3. Required test stub only; never called.
        @SuppressWarnings("removal") @Deprecated public int getRank() { return 0; }
        public VirtualFile findFileByPath(String path) { return null; }
        public VirtualFile findFileByPathIfCached(String path) { throw new UnsupportedOperationException(); }
        public VirtualFile refreshAndFindFileByPath(String path) { throw new UnsupportedOperationException(); }
        protected String extractRootPath(String path) { throw new UnsupportedOperationException(); }
        public void refresh(boolean asynchronous) { throw new UnsupportedOperationException(); }
        // The minimum SDK still requires this legacy abstract method; no test calls it.
        @Deprecated public void refreshIoFiles(Iterable<? extends java.io.File> files, boolean async, boolean recursive, Runnable callback) { throw new UnsupportedOperationException(); }
        public void refreshNioFiles(Iterable<? extends Path> files, boolean async, boolean recursive, Runnable callback) { throw new UnsupportedOperationException(); }
        public void refreshFiles(Iterable<? extends VirtualFile> files, boolean async, boolean recursive, Runnable callback) { throw new UnsupportedOperationException(); }
        public Set<WatchRequest> replaceWatchedRoots(Collection<WatchRequest> old, Collection<String> recursive, Collection<String> flat) { throw new UnsupportedOperationException(); }
        public void registerAuxiliaryFileOperationsHandler(LocalFileOperationsHandler handler) { throw new UnsupportedOperationException(); }
        public void unregisterAuxiliaryFileOperationsHandler(LocalFileOperationsHandler handler) { throw new UnsupportedOperationException(); }
        public com.intellij.openapi.util.io.FileAttributes getAttributes(VirtualFile file) { throw new UnsupportedOperationException(); }
        public VirtualFile createChildDirectory(Object requestor, VirtualFile parent, String name) { throw new UnsupportedOperationException(); }
        public VirtualFile createChildFile(Object requestor, VirtualFile parent, String name) { throw new UnsupportedOperationException(); }
        public VirtualFile copyFile(Object requestor, VirtualFile file, VirtualFile parent, String name) { throw new UnsupportedOperationException(); }
        public void deleteFile(Object requestor, VirtualFile file) { throw new UnsupportedOperationException(); }
        public void moveFile(Object requestor, VirtualFile file, VirtualFile parent) { throw new UnsupportedOperationException(); }
        public void renameFile(Object requestor, VirtualFile file, String name) { throw new UnsupportedOperationException(); }
        public boolean exists(VirtualFile file) { throw new UnsupportedOperationException(); }
        public String[] list(VirtualFile file) { throw new UnsupportedOperationException(); }
        public boolean isDirectory(VirtualFile file) { throw new UnsupportedOperationException(); }
        public long getTimeStamp(VirtualFile file) { throw new UnsupportedOperationException(); }
        public void setTimeStamp(VirtualFile file, long time) { throw new UnsupportedOperationException(); }
        public boolean isWritable(VirtualFile file) { throw new UnsupportedOperationException(); }
        public void setWritable(VirtualFile file, boolean writable) { throw new UnsupportedOperationException(); }
        public byte[] contentsToByteArray(VirtualFile file) { throw new UnsupportedOperationException(); }
        public java.io.InputStream getInputStream(VirtualFile file) { throw new UnsupportedOperationException(); }
        public java.io.OutputStream getOutputStream(VirtualFile file, Object requestor, long stamp, long time) { throw new UnsupportedOperationException(); }
        public long getLength(VirtualFile file) { throw new UnsupportedOperationException(); }
    }
    private static final class TestProperties extends PropertiesComponent {
        private final Map<String, String> values = new HashMap<>();
        public void unsetValue(String name) { values.remove(name); }
        public boolean isValueSet(String name) { return values.containsKey(name); }
        public String getValue(String name) { return values.get(name); }
        public void setValue(String name, String value) { if (value == null) values.remove(name); else values.put(name, value); }
        public void setValue(String name, String value, String defaultValue) { setValue(name, Objects.equals(value, defaultValue) ? null : value); }
        public void setValue(String name, float value, float defaultValue) { setValue(name, value == defaultValue ? null : Float.toString(value)); }
        public void setValue(String name, int value, int defaultValue) { setValue(name, value == defaultValue ? null : Integer.toString(value)); }
        public void setValue(String name, boolean value, boolean defaultValue) { setValue(name, value == defaultValue ? null : Boolean.toString(value)); }
        // Required legacy abstract methods of the SDK's test double; production never calls them.
        @Deprecated public String[] getValues(String name) { return values.containsKey(name) ? values.get(name).split("\n") : null; }
        @Deprecated public void setValues(String name, String[] value) { setValue(name, value == null ? null : String.join("\n", value)); }
        public List<String> getList(String name) { return values.containsKey(name) ? List.of(values.get(name).split("\n")) : null; }
        public void setList(String name, Collection<String> value) { setValue(name, value == null ? null : String.join("\n", value)); }
        public boolean updateValue(String name, boolean value) { boolean old = getBoolean(name); setValue(name, value); return old != value; }
    }
}
