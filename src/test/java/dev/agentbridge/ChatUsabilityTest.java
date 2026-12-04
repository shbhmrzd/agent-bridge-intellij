package dev.agentbridge;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import javax.swing.*;

/** Search, replacement integrity, bounded history browsing and rendered controls. */
public final class ChatUsabilityTest {
    private static int passed;
    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name); passed++; System.out.println("PASS " + name);
    }
    private static <T> T get(CompletableFuture<T> value) throws Exception { return value.get(10, TimeUnit.SECONDS); }
    private static void fails(CompletableFuture<?> value, String name) throws Exception {
        try { get(value); throw new AssertionError(name); }
        catch (ExecutionException expected) { check(true, name); }
    }
    private static ConversationStore.Turn turn(String question, String answer) {
        return new ConversationStore.Turn(UUID.randomUUID().toString(), "Claude", "fixture-model", question, answer, ConversationStore.Status.COMPLETED);
    }
    private static ConversationStore.Chat chat(String title, long time, List<ConversationStore.Turn> turns) {
        return new ConversationStore.Chat(1, UUID.randomUUID().toString(), title, time, turns, false);
    }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("agent-bridge-usability-");
        try {
            var store = new ConversationStore(root.resolve("search"));
            var old = chat("Storage design", 1, List.of(turn("Earlier MATCH 🌍", "Résumé [a-z].* details")));
            var recent = chat("Queue DESIGN", 2, List.of(turn("Other question", "Different answer")));
            store.create(old); store.create(recent);
            check(store.search("  design  ", () -> false).stream().map(ConversationStore.Summary::id).toList().equals(List.of(recent.id(), old.id())), "search ignores case and surrounding whitespace, preserving recent-first order");
            check(store.search("earlier match 🌍", () -> false).getFirst().id().equals(old.id()), "search matches user messages including Unicode");
            check(store.search("RÉSUMÉ", () -> false).size() == 1, "search matches assistant text with Unicode case folding");
            check(store.search("[a-z].*", () -> false).size() == 1 && store.search(".*?", () -> false).isEmpty(), "search treats metacharacters literally instead of evaluating a pattern");
            check(store.search("  ", () -> false).size() == 2, "clearing a search restores the full list");
            String corrupt = UUID.randomUUID().toString(); Files.writeString(root.resolve("search/" + corrupt + ".json"), "{broken");
            check(store.list().size() == 3 && store.search("design", () -> false).size() == 2, "unreadable chats remain manageable without blocking search results");
            try { store.search("design", () -> true); throw new AssertionError(); }
            catch (CancellationException expected) { check(true, "superseded searches stop before reading more files"); }
            var many = new ArrayList<ConversationStore.Turn>();
            for (int i = 0; i < 100; i++) many.add(turn("Question " + i, "Answer " + i));
            var longChat = chat("Long conversation", 3, many); store.create(longChat);
            check(store.search("question 0", () -> false).getFirst().id().equals(longChat.id()), "search includes exchanges outside the latest display page");
            Object owner = new Object();
            try (var archive = new ConversationArchive(store)) {
                get(archive.resume(longChat.id(), owner));
                var replacement = turn("Revised question", "");
                fails(archive.begin(longChat.id(), new Object(), replacement, many.getLast().id()), "another chat surface cannot replace an owned exchange");
                fails(archive.begin(longChat.id(), owner, replacement, many.getFirst().id()), "only the latest exchange can be replaced");
                check(store.read(longChat.id()).equals(longChat), "rejected replacement leaves the saved transcript unchanged");
                var replaced = get(archive.begin(longChat.id(), owner, replacement, many.getLast().id()));
                check(replaced.turns().size() == 100 && replaced.turns().subList(0, 99).equals(many.subList(0, 99))
                    && replaced.title().equals(longChat.title()), "retry at the retention limit preserves the title and every earlier exchange");
                fails(archive.finish(longChat.id(), owner, many.getLast().id(), "late answer", ConversationStore.Status.COMPLETED), "a superseded response cannot overwrite its replacement");
                get(archive.finish(longChat.id(), owner, replacement.id(), "replacement answer", ConversationStore.Status.COMPLETED));
                check(new ConversationStore(root.resolve("search")).read(longChat.id()).turns().getLast().assistant().equals("replacement answer"), "replacement survives an archive restart");
                get(archive.rename(old.id(), owner, "Renamed topic"));
                check(get(archive.search("renamed", () -> false)).size() == 1 && get(archive.search("storage design", () -> false)).isEmpty(), "rename immediately updates searchable titles");
                get(archive.delete(old.id(), owner));
                check(get(archive.search("earlier match", () -> false)).isEmpty(), "delete removes message content from subsequent searches");
                get(archive.delete(longChat.id(), owner));
                fails(archive.begin(longChat.id(), owner, turn("Late retry", ""), replacement.id()), "a retry cannot resurrect a deleted conversation");
            }
            var full = new ConversationStore(root.resolve("full"));
            for (int i = 0; i < 100; i++) full.create(chat("Chat " + i, i, List.of(turn("Q", "A"))));
            var overflow = chat("Hidden overflow", 0, List.of(turn("Q", "A")));
            Files.writeString(root.resolve("full/" + overflow.id() + ".json"), Json.GSON.toJson(overflow));
            try { full.search("no match", () -> false); throw new AssertionError(); }
            catch (java.io.IOException expected) { check(true, "search enforces the file-count bound even when no chats match"); }
            SwingUtilities.invokeAndWait(() -> browsing(longChat, Path.of(args[0])));
            System.out.println("Passed " + passed + " chat usability checks (search, retries and paged Swing layouts).");
        } finally {
            try (var paths = Files.walk(root)) { for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path); }
        }
    }
    private static void layout(Container component) {
        component.doLayout(); for (Component child : component.getComponents()) if (child instanceof Container c) layout(c);
    }
    private static void browsing(ConversationStore.Chat chat, Path output) {
        try {
            var surface = new ChatSurface(); int[] grows = {0};
            surface.putClientProperty("agentBridge.conversation", (Runnable) () -> grows[0]++);
            surface.restore(chat);
            check(grows[0] == 1, "resuming saved history expands a selection popup");
            check(surface.transcript.getComponentCount() == 30 && surface.page.getText().equals("86–100 of 100"), "long chats initially render only the latest fifteen exchanges");
            var latestAnswer = (ChatSurface.Card)surface.transcript.getComponent(29);
            latestAnswer.changes(List.of("Queue.java"));
            Set<String> seen = new HashSet<>(); int pages = 0, cardsSeen = 0;
            do {
                if (pages > 0) surface.older.doClick();
                check(surface.transcript.getComponentCount() <= 30, "history page keeps rendering bounded: " + pages);
                for (Component child : surface.transcript.getComponents()) seen.add(((ChatSurface.Card)child).source.toString());
                cardsSeen += surface.transcript.getComponentCount();
                pages++;
            } while (surface.older.isEnabled());
            check(seen.size() == 200 && cardsSeen == 200 && pages == 7, "every retained question and answer is reachable exactly once through earlier pages");
            check(!surface.retry.isEnabled() && !surface.edit.isEnabled() && surface.page.getText().equals("1–10 of 100"), "older pages cannot accidentally retry or edit a different exchange");
            surface.newer.doClick(); check(surface.page.getText().equals("11–25 of 100"), "Newer reverses Older without overlapping pages or a provider request");
            surface.latest.doClick();
            check(surface.atLatest() && surface.transcript.getComponent(29) == latestAnswer && latestAnswer.actions.getComponentCount() == 2,
                "returning to Latest preserves live review controls without replaying stored proposals");
            surface.chatControls(false, false);
            check(!surface.older.isEnabled() && !surface.retry.isEnabled() && !surface.edit.isEnabled(), "streaming disables page changes and revision actions");
            surface.chatControls(true, true);
            surface.older.doClick(); surface.showLatest();
            check(surface.atLatest(), "sending from an older page returns to the current exchange");
            surface.welcome();
            check(!surface.paging.isVisible() && surface.transcript.getComponentCount() == 0 && !surface.retry.isEnabled(), "New chat clears page state and revision controls");
            for (int size : new int[]{1, 15, 16, 30, 31, 100}) {
                var bounded = new ConversationStore.Chat(1, chat.id(), chat.title(), 1, chat.turns().subList(0, size), false);
                surface.restore(bounded);
                check(surface.transcript.getComponentCount() == Math.min(size, 15) * 2 && surface.paging.isVisible() == (size > 15), "page boundaries handle " + size + " exchanges");
            }
            for (boolean dark : new boolean[]{false, true}) {
                UIManager.put("Panel.background", new Color(dark ? 0x24262b : 0xf7f8fa));
                UIManager.put("Label.foreground", new Color(dark ? 0xe1e4eb : 0x252a34));
                for (boolean inline : new boolean[]{false, true}) {
                    var view = new ChatSurface(); if (inline) view.inlineMode(); view.restore(chat);
                    int width = inline ? 340 : 280;
                    view.setSize(width, 650); for (int i = 0; i < 5; i++) layout(view);
                    check(view.page.getWidth() >= view.page.getPreferredSize().width && view.composer.getHeight() >= 50
                        && view.retry.getWidth() >= view.retry.getPreferredSize().width, "narrow history/retry controls fit: " + dark + "/" + inline);
                    BufferedImage image = new BufferedImage(width, 650, BufferedImage.TYPE_INT_RGB);
                    Graphics2D graphics = image.createGraphics(); view.printAll(graphics); graphics.dispose();
                    ImageIO.write(image, "png", output.resolve("history-browse-" + dark + "-" + inline + ".png").toFile());
                    view.editing(true); view.composer.setText("Revise this question before resending.");
                    for (int i = 0; i < 5; i++) layout(view);
                    check(view.cancelEdit.isVisible() && view.send.getText().equals("Resend") && view.composer.getHeight() >= 50,
                        "edit mode exposes cancellation and keeps a usable composer: " + dark + "/" + inline);
                    graphics = image.createGraphics(); view.printAll(graphics); graphics.dispose();
                    ImageIO.write(image, "png", output.resolve("history-edit-" + dark + "-" + inline + ".png").toFile());
                }
            }
            var results = new SavedChatsPanel(); results.search.setText("unmatched"); results.entries(List.of(), null); results.enabled(true);
            check(results.status.getText().startsWith("No matching") && !results.rename.isEnabled() && !results.delete.isEnabled(), "no-match search explains the empty list and disables management actions");
            results.search.setText(""); results.entries(List.of(), null);
            check(results.status.getText().startsWith("No saved"), "empty archive is distinct from an unsuccessful search");
            results.search.setText("Question"); results.entries(List.of(new ConversationStore.Summary(chat.id(), chat.title(), 1, true)), chat.id()); results.enabled(true);
            check(results.list.getSelectedValue().id().equals(chat.id()) && results.status.getText().contains("matching"), "search results preserve selection and identify filtered counts");
            results.setSize(520, 340); layout(results);
            BufferedImage image = new BufferedImage(520, 340, BufferedImage.TYPE_INT_RGB); var graphics = image.createGraphics();
            results.printAll(graphics); graphics.dispose(); ImageIO.write(image, "png", output.resolve("history-search.png").toFile());
            results.searchFailed("Storage unavailable"); results.enabled(true);
            check(results.entries.isEmpty() && !results.rename.isEnabled() && !results.delete.isEnabled()
                && results.status.getText().equals("Storage unavailable"), "failed search clears stale matches before re-enabling list controls");
        } catch (Exception error) { throw new RuntimeException(error); }
    }
}
