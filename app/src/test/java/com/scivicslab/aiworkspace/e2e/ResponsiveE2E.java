package com.scivicslab.aiworkspace.e2e;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitForSelectorState;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import javax.tools.ToolProvider;

/**
 * E2E: the four themes and the phone, tablet and PC layouts of every screen
 * (FourThemesAndResponsive_261227_oo01).
 *
 * <p>It starts the portal jar itself, twice (the workstation catalog and the Pod's), with an empty
 * {@code user.home}, a working directory holding a stand-in {@code quarkus-chat-ui.jar} that only
 * opens its HTTP port, and a conversation database it writes. No real tool is started or stopped.</p>
 *
 * <pre>
 * java -cp playwright.jar:h2.jar ResponsiveE2E.java portal.jar chromium geometry.txt [shots-dir]
 * </pre>
 *
 * The geometry file holds the positions of the columns and tables at 1440x900. When it does not
 * exist it is written from the portal under test, so the first run is made against the version
 * whose layout is to be kept. Exits 0 when every check passes.
 */
public class ResponsiveE2E {

    record Size(int width, int height, boolean touch) {
        boolean phone() { return width <= 699; }
        boolean middle() { return width >= 700 && width <= 1099; }
        String name() { return width + "x" + height; }
    }

    static final List<Size> SIZES = List.of(
            new Size(390, 844, true), new Size(667, 375, true), new Size(844, 390, true),
            new Size(768, 1024, true), new Size(1024, 768, true), new Size(1440, 900, false));
    static final List<String> SHOT_SIZES = List.of("390x844", "768x1024", "1440x900");

    static final List<String> THEMES = List.of("mist", "dusk", "black", "zenburn", "dracula", "chalkboard", "wine", "light-clean", "light-warm");
    static final List<String> VARIABLES = List.of("bg-primary", "bg-secondary", "bg-tertiary", "user-bg", "code-bg",
            "text-primary", "text-secondary", "accent-blue", "accent-green", "accent-red", "accent-yellow",
            "accent-mauve", "accent-cyan", "on-accent", "control-border", "border-color");
    static final Map<String, String> PALETTE = Map.of(
            "mist", "#c4c9d2 #b9bfca #d5d9e0 #d0d8ea #cdd2da #182033 #38415a #1b3fae #0d4f2e #8a1622 #5e3d00 #58289a #0b4a5a #ffffff #5c6478 #9ca4b3",
            "dusk", "#3d4454 #343b4a #4a5263 #44506e #323846 #edf1fa #c9d0de #b3c7ff #a5dcb8 #ffbcbc #f0d08a #dcc4fa #a0dbe6 #182033 #9ba5ba #5f697e",
            "black", "#000000 #101010 #1e1e1e #1c2636 #0c0c0c #d4d4d4 #a0a0a0 #7db4ff #7fd09a #ff9a9a #e0c070 #cda8f5 #7fd0dc #000000 #7a7a7a #333333",
            "zenburn", "#3f3f3f #333333 #4a4a4a #4a5058 #2f2f2f #dcdccc #c8c8b8 #94cfd3 #aed0ae #ecbcbc #f0dfaf #e6c0e0 #93e0e3 #2b2b2b #a0a094 #5f5f5f",
            "dracula", "#282a36 #21222c #383a4a #3d3a56 #1e1f29 #f8f8f2 #b9c0dc #c9a6fb #50fa7b #ff9c9c #f1fa8c #ff92d0 #8be9fd #21222c #8791bd #44475a",
            "chalkboard", "#1a4534 #153a2b #245440 #295c47 #113125 #f2f5ee #c8d8ca #aae6ca #9fe0ad #ffc0b8 #f2dc86 #e0c8fa #9ce2dc #0e261b #8fb29f #37664f",
            "wine", "#26040b #1a0207 #3a0a14 #480e1b #160105 #f3e2e0 #d3b0b0 #f5c2a0 #9bd6a4 #ffa3a3 #efcb80 #e3b8f0 #92d4dc #1a0207 #a87880 #5c1f2c",
            "light-clean", "#ffffff #f0f2f5 #e4e6eb #e7f3ff #f6f8fa #1c1e21 #5e656e #0260ce #03742b #c90632 #825e00 #7542db #026e85 #ffffff #7e8185 #ced0d4",
            "light-warm", "#faf6f0 #f0ebe3 #e6dfd5 #eee8de #ede7dd #3d3529 #695f50 #34667f #45693a #a53e40 #7c5b01 #725393 #226b67 #ffffff #867b6d #d5cec4");
    static final Map<String, String> OLD_NAMES = Map.ofEntries(
            Map.entry("forest", "chalkboard"), Map.entry("dark-catppuccin", "dusk"), Map.entry("dark-nord", "dusk"), Map.entry("dark-blue", "dusk"),
            Map.entry("dark-green", "dusk"), Map.entry("dark-red", "dusk"), Map.entry("light-blue", "mist"),
            Map.entry("light-green", "mist"), Map.entry("light-red", "mist"), Map.entry("light-clean", "light-clean"),
            Map.entry("light-warm", "light-warm"), Map.entry("no-such-theme", "mist"));

    static final String CHAT_UI = "quarkus-chat-ui-cloud-llm";
    static final int PORT = 29400;
    static final int POD_PORT = 29420;

    static String browserName = "chromium";
    static Path shots;
    static int passes = 0;
    static int failures = 0;
    static final StringBuilder geometry = new StringBuilder();
    static final HttpClient http = HttpClient.newHttpClient();

    interface Step { void run() throws Exception; }

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + what);
        if (ok) passes++; else failures++;
    }

    /** Runs a step; one that cannot be carried out, such as pressing a button that is not there, is a failure. */
    static void step(String what, Step s) {
        try {
            s.run();
        } catch (Exception | AssertionError e) {
            check(false, what + ": " + String.valueOf(e.getMessage()).lines().limit(3).toList());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("usage: portal.jar chromium|webkit geometry.txt [shots-dir]");
        Path jar = Path.of(args[0]).toAbsolutePath();
        browserName = args[1];
        Path geometryFile = Path.of(args[2]);
        shots = args.length > 3 ? Files.createDirectories(Path.of(args[3])) : null;

        // A fixed name: the Conversations screen shows the database's path, and its width follows that text.
        Path dir = Path.of(System.getProperty("java.io.tmpdir"), "responsive-e2e");
        deleteRecursively(dir);
        Files.createDirectories(dir);
        Path home = Files.createDirectories(dir.resolve("home"));
        Path works = Files.createDirectories(home.resolve("works"));
        writeStandIn(works.resolve("quarkus-chat-ui.jar"), dir);
        Path db = writeConversations(dir);

        List<Process> portals = new ArrayList<>();
        try (Playwright playwright = Playwright.create()) {
            portals.add(startPortal(jar, home, works, dir.resolve("portal.log"), PORT,
                    "-Dai-workspace.port-range=" + PORT + "-" + (POD_PORT - 1),
                    "-Dai-workspace.conversation-log.db-path=" + db,
                    "-Dai-workspace.conversation-log.scan-dir=" + works));
            portals.add(startPortal(jar, home, works, dir.resolve("pod.log"), POD_PORT,
                    "-Dai-workspace.port-range=" + POD_PORT + "-29449",
                    "-Dai-workspace.catalog=ai-workspace-tools-pod.yaml"));
            startInstance();
            BrowserType type = "webkit".equals(browserName) ? playwright.webkit() : playwright.chromium();
            try (Browser browser = type.launch()) {
                themeChoice(browser);
                for (int width : new int[] {320, 360, 390}) headerRow(browser, width);
                for (Size s : SIZES) walk(browser, s);
            }
        } finally {
            for (Process p : portals) stop(p);
        }

        if (!Files.exists(geometryFile)) {
            Files.writeString(geometryFile, geometry.toString());
            System.out.println("geometry written to " + geometryFile);
        } else {
            compareGeometry(Files.readString(geometryFile));
        }
        System.out.println("RESULT " + browserName + ": " + passes + " passed, " + failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }

    // --- the screens -----------------------------------------------------------------------------

    static String url(String path) { return "http://localhost:" + PORT + path; }
    static String podUrl() { return "http://localhost:" + POD_PORT + "/"; }

    static BrowserContext context(Browser browser, Size s) {
        return browser.newContext(new Browser.NewContextOptions().setViewportSize(s.width, s.height)
                .setHasTouch(s.touch).setIsMobile(s.touch).setDeviceScaleFactor(s.touch ? 2 : 1));
    }

    static Page open(BrowserContext ctx, String url) {
        Page page = ctx.newPage();
        page.setDefaultTimeout(4000);
        page.navigate(url);
        page.waitForLoadState(LoadState.LOAD);
        // Colours must not be read, or photographed, half way between two themes.
        page.addStyleTag(new Page.AddStyleTagOptions().setContent("* { transition: none !important; }"));
        page.waitForTimeout(300);
        return page;
    }

    static String attribute(Page page) {
        return String.valueOf(page.evaluate("() => document.documentElement.getAttribute('data-theme')"));
    }

    @SuppressWarnings("unchecked")
    static void themeChoice(Browser browser) {
        System.out.println("== themes");
        try (BrowserContext ctx = context(browser, SIZES.get(5))) {
            Page page = open(ctx, url("/"));
            step("theme choices", () -> {
                List<String> options = (List<String>) page.evaluate("() => Array.from(document.querySelectorAll("
                        + "'#theme-select option'), o => o.value + ':' + o.textContent.trim())");
                check(options.equals(List.of("mist:Mist", "dusk:Dusk", "black:Black", "zenburn:Zenburn", "dracula:Dracula", "chalkboard:Chalkboard", "wine:Wine",
                        "light-clean:Light Clean", "light-warm:Light Warm")),
                        "nine themes: " + options);
                check("mist".equals(attribute(page)) && "mist".equals(page.locator("#theme-select").inputValue()),
                        "first visit is Mist: " + attribute(page));
            });
            for (String theme : THEMES) {
                step("palette of " + theme, () -> {
                    page.evaluate("t => document.documentElement.setAttribute('data-theme', t)", theme);
                    String got = String.valueOf(page.evaluate("names => { const s = getComputedStyle(document.documentElement);"
                            + " return names.map(n => s.getPropertyValue('--' + n).trim()).join(' '); }", VARIABLES));
                    check(got.equalsIgnoreCase(PALETTE.get(theme)), "palette of " + theme + ": " + got);
                });
            }
            for (Map.Entry<String, String> old : OLD_NAMES.entrySet()) {
                step("saved name " + old.getKey(), () -> {
                    page.evaluate("t => localStorage.setItem('sp-theme', t)", old.getKey());
                    page.reload();
                    page.waitForLoadState(LoadState.LOAD);
                    check(old.getValue().equals(attribute(page)) && old.getValue().equals(page.locator("#theme-select").inputValue()),
                            "saved " + old.getKey() + " is read as " + old.getValue() + ": " + attribute(page));
                });
            }
            step("chosen theme is kept", () -> {
                page.selectOption("#theme-select", "light-warm");
                page.navigate(url("/env-config"));
                page.waitForLoadState(LoadState.LOAD);
                check("light-warm".equals(attribute(page)), "Env Config shows the chosen theme: " + attribute(page));
                String bg = String.valueOf(page.evaluate("() => getComputedStyle(document.body).backgroundColor"));
                check("rgb(250, 246, 240)".equals(bg), "Env Config's background is that theme's: " + bg);
                page.evaluate("() => localStorage.setItem('sp-theme', 'dark-nord')");
                page.reload();
                check("dusk".equals(attribute(page)), "Env Config reads an old name: " + attribute(page));
            });
        }
    }

    /** On a phone the parts of the header share one row, and none of them sticks out or is cut off. */
    static void headerRow(Browser browser, int width) {
        System.out.println("== header at " + width);
        try (BrowserContext ctx = context(browser, new Size(width, 800, true))) {
            Page page = open(ctx, url("/"));
            for (String theme : THEMES) {
                String at = width + " header in " + theme;
                step(at, () -> {
                    page.evaluate("t => { document.documentElement.setAttribute('data-theme', t);"
                            + " document.getElementById('theme-select').value = t; }", theme);
                    page.waitForTimeout(100);
                    List<?> wrong = (List<?>) page.evaluate(HEADER_ROW);
                    check(wrong.isEmpty(), at + ": one row, whole" + (wrong.isEmpty() ? "" : " " + wrong));
                });
            }
        }
    }

    static void walk(Browser browser, Size s) {
        System.out.println("== " + s.name());
        try (BrowserContext ctx = context(browser, s)) {
            step(s.name() + " dashboard", () -> dashboard(open(ctx, url("/")), s));
            step(s.name() + " conversations", () -> conversations(open(ctx, url("/conversations?q=haystack")), s));
            step(s.name() + " catalog", () -> {
                Page page = open(ctx, url("/catalog"));
                page.waitForSelector("#catalog-shown-tools tr");
                tables(page, s, "catalog", "table.catalog-table");
                common(page, s, "catalog");
            });
            step(s.name() + " settings", () -> {
                Page page = open(ctx, url("/settings"));
                tables(page, s, "settings", "table.settings-table");
                common(page, s, "settings");
            });
            step(s.name() + " env-config", () -> {
                Page page = open(ctx, url("/env-config"));
                common(page, s, "env-config");
            });
            step(s.name() + " pod dashboard", () -> {
                Page page = open(ctx, podUrl());
                page.waitForSelector("#pod-tools tbody tr");
                podRows(page, s);
                common(page, s, "pod");
            });
        }
    }

    static void dashboard(Page page, Size s) {
        String at = s.name() + " dashboard";
        page.waitForSelector("tr[data-tool] .cell-state");
        if (s.width == 1440) {
            record(page, "dashboard", "main", ".screen-nav", ".inst-table", ".inst-table th", ".tool-grid", ".tool-tile");
        }
        step(at + " instances", () -> {
            List<BoundingBox> c = boxes(page, "tr[data-tool] > td");
            check(c.size() == 5, at + ": an instance has five cells: " + c.size());
            if (s.phone()) {
                BoundingBox name = c.get(0), state = c.get(2), port = c.get(1), activity = c.get(3), actions = c.get(4);
                check(state.y < name.y + name.height && state.x > name.x, at + ": name and state share a line");
                check(port.y >= name.y + name.height - 1 && activity.y >= port.y + port.height - 1
                        && actions.y >= activity.y + activity.height - 1, at + ": port, activity and buttons are stacked");
            } else {
                check(c.stream().allMatch(b -> Math.abs(b.y - c.get(0).y) < 2), at + ": an instance is one row of five columns");
                check(page.locator(".inst-table thead").isVisible(), at + ": the column headings are shown");
            }
        });
        step(at + " tools", () -> {
            long columns = boxes(page, ".tool-grid > .tool-tile").stream().map(b -> Math.round(b.x)).distinct().count();
            if (s.phone()) check(columns == 1, at + ": tool cards are in one column: " + columns);
            else check(columns >= 2, at + ": tool cards are side by side: " + columns);
        });
        common(page, s, "dashboard");
        step(at + " detail", () -> {
            page.locator("tr[data-tool] button", new Page.LocatorOptions().setHasText("Detail")).click();
            page.waitForSelector("tr.inst-detail-row dl");
            page.waitForTimeout(500);
            check(page.locator("tr.inst-detail-row .detail-log").isVisible(), at + ": Detail opens the log");
            inside(page, at + " detail");
            contrasts(page, at + " detail");
        });
        step(at + " launch form", () -> {
            page.locator("#tool-tile-" + CHAT_UI + " .btn-launch").first().click();
            inside(page, at + " launch form");
            contrasts(page, at + " launch form");
        });
        step(at + " directory dialog", () -> {
            page.evaluate("() => openDirBrowser('nothing')");
            page.waitForTimeout(500);
            inside(page, at + " directory dialog");
            contrasts(page, at + " directory dialog");
            page.evaluate("() => closeDirBrowser()");
        });
        step(at + " state colours", () -> {
            page.evaluate("""
                () => {
                  const box = document.createElement('div'); box.id = 'probe';
                  box.innerHTML = ['READY','STARTING','FAILED','STOPPED'].map(s =>
                      `<span class="state-pill state-${s}">${s}</span><span class="badge badge-${s}">${s}</span>`).join('')
                    + '<table class="broker-queues"><tr><td class="ep-up">up</td><td class="ep-down">down</td></tr></table>';
                  document.querySelector('main').prepend(box);
                }""");
            contrasts(page, at + " state colours");
        });
    }

    static void podRows(Page page, Size s) {
        String at = s.name() + " pod";
        if (s.width == 1440) record(page, "pod", "#pod-tools", "#pod-tools th");
        List<BoundingBox> c = boxes(page, "#pod-tools tr[data-pod-tool]:first-child > td");
        if (s.phone()) {
            check(c.get(1).y < c.get(0).y + c.get(0).height && c.get(2).y >= c.get(0).y + c.get(0).height - 1,
                    at + ": a tool is a card");
        } else {
            check(c.stream().allMatch(b -> Math.abs(b.y - c.get(0).y) < 2), at + ": a tool is one row");
        }
        step(at + " logs", () -> {
            page.locator("#pod-tools tr[data-pod-tool] button:has-text('Logs')").first().click();
            page.waitForTimeout(500);
            check(page.locator("#pod-tools .detail-log").first().isVisible(), at + ": Logs opens the log");
        });
    }

    /** On a phone every row is a card with its cells stacked; wider, a row is a row. */
    static void tables(Page page, Size s, String screen, String table) {
        String at = s.name() + " " + screen;
        if (s.width == 1440) record(page, screen, table, table + " th");
        String stacked = """
            sel => {
              let stacked = 0, rows = 0, rowwise = 0;
              for (const tr of document.querySelectorAll(sel + ' tbody tr')) {
                const b = Array.from(tr.children).map(td => td.getBoundingClientRect()).filter(r => r.height > 0);
                if (b.length < 2) continue;
                rows++;
                if (b.every((r, i) => i === 0 || r.top >= b[i - 1].bottom - 1)) stacked++;
                if (b.every(r => Math.abs(r.top - b[0].top) < 2)) rowwise++;
              }
              return [rows, stacked, rowwise];
            }""";
        List<?> n = (List<?>) page.evaluate(stacked, table);
        int rows = ((Number) n.get(0)).intValue();
        if (s.phone()) check(rows > 0 && ((Number) n.get(1)).intValue() == rows, at + ": every row is a card " + n);
        else check(rows > 0 && ((Number) n.get(2)).intValue() == rows, at + ": every row is a table row " + n);
    }

    static void conversations(Page page, Size s) {
        String at = s.name() + " conversations";
        page.waitForSelector(".conv-hit");
        if (s.width == 1440) record(page, "conversations", "main", ".conv-results", ".conv-detail", ".conv-split");
        step(at + " results", () -> {
            if (s.phone()) {
                check(onScreen(page, ".conv-results") && !onScreen(page, ".conv-detail"), at + ": only the results are shown");
                check(onScreen(page, "#pane-tabs button[data-pane=results]") && onScreen(page, "#pane-tabs button[data-pane=turn]"),
                        at + ": the Results and Turn buttons are at the bottom");
                check(height(page, ".conv-results") >= 100, at + ": the results have room: " + height(page, ".conv-results"));
            } else {
                BoundingBox r = page.locator(".conv-results").boundingBox(), d = page.locator(".conv-detail").boundingBox();
                check(d.x >= r.x + r.width - 1 && Math.abs(d.y - r.y) < 2, at + ": results and turn are two columns");
                if (s.middle()) check(r.width <= 320, at + ": the results column is narrower: " + r.width);
                check(!onScreen(page, "#pane-tabs button"), at + ": no pane buttons");
            }
            check(fits(page), at + ": the page does not get longer than the window");
        });
        common(page, s, "conversations-results");
        step(at + " turn", () -> {
            press(page, s, ".conv-hit");
            page.waitForSelector(".conv-msg", new Page.WaitForSelectorOptions().setState(WaitForSelectorState.ATTACHED));
            page.waitForTimeout(500);
            if (s.phone()) check(onScreen(page, ".conv-turn-where") && !onScreen(page, ".conv-results"),
                    at + ": choosing a result shows the turn");
            else check(onScreen(page, ".conv-turn-where") && onScreen(page, ".conv-results"), at + ": the turn is beside the results");
            check(onScreen(page, ".conv-turn-back") && onScreen(page, ".conv-turn-forward"), at + ": the arrows are on the screen");
            check(height(page, ".conv-messages") >= 40 && height(page, "#conv-text") >= 60,
                    at + ": messages and text have room: " + height(page, ".conv-messages") + " / " + height(page, "#conv-text"));
            check(fits(page), at + ": the page does not get longer than the window with a turn open");
        });
        common(page, s, "conversations");
        step(at + " meta colours", () -> {
            page.evaluate("""
                () => { const list = document.querySelector('.conv-messages');
                  for (const t of ['user','to-llm','from-llm','to-tool','from-tool','meta']) {
                    const d = document.createElement('div'); d.className = 'conv-msg selected ' + t;
                    d.innerHTML = '<span class="conv-msg-dir">' + t + '</span>';
                    list.prepend(d); } }""");
            contrasts(page, at + " direction colours");
        });
        if (s.phone()) {
            step(at + " back to results", () -> {
                press(page, s, "#pane-tabs button[data-pane=results]");
                check(onScreen(page, ".conv-results") && !onScreen(page, ".conv-detail"), at + ": Results goes back");
                press(page, s, "#pane-tabs button[data-pane=turn]");
                check(onScreen(page, ".conv-detail") && !onScreen(page, ".conv-results"), at + ": Turn comes forward");
            });
        } else {
            step(at + " border", () -> {
                double before = width(page, ".conv-results");
                if (s.touch) drag(page, "#conv-splitter", 60); else mouseDrag(page, "#conv-splitter", 60);
                double after = width(page, ".conv-results");
                check(Math.abs(after - before - 60) <= 3, at + ": the border moves by " + (s.touch ? "finger" : "mouse")
                        + ": " + before + " -> " + after);
                page.reload();
                page.waitForSelector(".conv-results");
                check(Math.abs(width(page, ".conv-results") - after) <= 2, at + ": the width is kept");
                page.evaluate("() => localStorage.removeItem('sp-conv-left')");
            });
        }
    }

    /** What every screen has to satisfy in every theme. */
    static void common(Page page, Size s, String screen) {
        String at = s.name() + " " + screen;
        inside(page, at);
        contrasts(page, at);
        if (s.touch) {
            List<?> small = (List<?>) page.evaluate(SMALL_TARGETS);
            check(small.isEmpty(), at + ": buttons are at least 40px high " + small);
        }
        if (s.phone()) {
            List<?> small = (List<?>) page.evaluate(SMALL_TEXT_BOXES);
            check(small.isEmpty(), at + ": boxes to type in have 16px text " + small);
        }
        if (shots != null && SHOT_SIZES.contains(s.name()) && !"conversations-results".equals(screen)) {
            for (String theme : THEMES) {
                page.evaluate("t => { document.documentElement.setAttribute('data-theme', t);"
                        + " const sel = document.getElementById('theme-select'); if (sel) sel.value = t; }", theme);
                // Transitions of the colours have to end before the picture is taken.
                page.waitForTimeout(300);
                page.screenshot(new Page.ScreenshotOptions().setPath(shots.resolve(theme + "-" + s.name() + "-" + screen + ".png")));
            }
        }
    }

    static void contrasts(Page page, String what) {
        String was = attribute(page);
        for (String theme : THEMES) {
            page.evaluate("t => document.documentElement.setAttribute('data-theme', t)", theme);
            // Transitions of the colours have to end before they are read.
            page.waitForTimeout(250);
            List<?> low = (List<?>) page.evaluate(LOW_CONTRAST);
            check(low.isEmpty(), what + " in " + theme + ": contrast is 4.5 or more"
                    + (low.isEmpty() ? "" : " " + low.size() + " " + low.stream().limit(5).toList()));
        }
        page.evaluate("t => document.documentElement.setAttribute('data-theme', t)", was);
    }

    static void inside(Page page, String what) {
        List<?> out = (List<?>) page.evaluate(OUTSIDE);
        check(out.isEmpty(), what + ": nothing is outside the screen" + (out.isEmpty() ? "" : " " + out));
    }

    // --- geometry --------------------------------------------------------------------------------

    static void record(Page page, String screen, String... selectors) {
        for (String sel : selectors) {
            Object lines = page.evaluate("s => Array.from(document.querySelectorAll(s), e => {"
                    + " const r = e.getBoundingClientRect(); return Math.round(r.left) + ' ' + Math.round(r.width); }).join(', ')", sel);
            geometry.append(screen).append(' ').append(sel).append(": ").append(lines).append('\n');
        }
    }

    static void compareGeometry(String expected) {
        System.out.println("== positions at 1440x900");
        List<String> now = geometry.toString().lines().toList();
        for (String line : expected.lines().toList()) {
            String key = line.substring(0, line.indexOf(':') + 1);
            String got = now.stream().filter(l -> l.startsWith(key)).findFirst().orElse(key + " missing");
            check(got.equals(line), "1440x900 unchanged: " + line + (got.equals(line) ? "" : " | now " + got));
        }
    }

    // --- helpers ---------------------------------------------------------------------------------

    static List<BoundingBox> boxes(Page page, String selector) {
        List<BoundingBox> out = new ArrayList<>();
        for (Locator l : page.locator(selector).all()) {
            BoundingBox b = l.boundingBox();
            if (b != null) out.add(b);
        }
        return out;
    }

    static double width(Page page, String selector) { return page.locator(selector).first().boundingBox().width; }
    static double height(Page page, String selector) { return page.locator(selector).first().boundingBox().height; }

    static boolean fits(Page page) {
        return (Boolean) page.evaluate("() => document.documentElement.scrollHeight <= innerHeight + 1");
    }

    static void press(Page page, Size s, String selector) {
        if (s.touch) page.locator(selector).first().tap(); else page.locator(selector).first().click();
        page.waitForTimeout(300);
    }

    static boolean onScreen(Page page, String selector) {
        return (Boolean) page.evaluate("""
            s => { const el = document.querySelector(s); if (!el) return false;
              const r = el.getBoundingClientRect();
              if (r.width < 1 || r.height < 1) return false;
              const x = Math.min(Math.max(r.left + r.width / 2, 0), innerWidth - 1), y = Math.min(Math.max(r.top + r.height / 2, 0), innerHeight - 1);
              const top = document.elementFromPoint(x, y);
              return r.right > 1 && r.left < innerWidth - 1 && r.top < innerHeight && !!top && el.contains(top); }""", selector);
    }

    static void mouseDrag(Page page, String selector, double dx) {
        BoundingBox b = page.locator(selector).boundingBox();
        double x = b.x + b.width / 2, y = b.y + b.height / 2;
        page.mouse().move(x, y);
        page.mouse().down();
        page.mouse().move(x + dx, y, new Mouse.MoveOptions().setSteps(5));
        page.mouse().up();
        page.waitForTimeout(300);
    }

    /** Drags a handle by a finger: real touch input in Chromium, the same pointer events made by hand in WebKit. */
    static void drag(Page page, String selector, double dx) {
        BoundingBox b = page.locator(selector).boundingBox();
        double x = b.x + b.width / 2, y = b.y + b.height / 2;
        if ("chromium".equals(browserName)) {
            CDPSession cdp = page.context().newCDPSession(page);
            touch(cdp, "touchStart", x, y);
            for (int i = 1; i <= 5; i++) touch(cdp, "touchMove", x + dx * i / 5, y);
            touch(cdp, "touchEnd", 0, 0);
        } else {
            page.evaluate("""
                a => { const el = document.querySelector(a.s);
                  const fire = (type, x) => el.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true,
                      pointerId: 77, pointerType: 'touch', isPrimary: true, button: 0,
                      buttons: type === 'pointerup' ? 0 : 1, clientX: x, clientY: a.y }));
                  fire('pointerdown', a.x);
                  for (let i = 1; i <= 5; i++) fire('pointermove', a.x + a.dx * i / 5);
                  fire('pointerup', a.x + a.dx); }""", Map.of("s", selector, "x", x, "y", y, "dx", dx));
        }
        page.waitForTimeout(300);
    }

    static void touch(CDPSession cdp, String type, double x, double y) {
        JsonArray points = new JsonArray();
        if (!"touchEnd".equals(type)) {
            JsonObject p = new JsonObject();
            p.addProperty("x", x);
            p.addProperty("y", y);
            points.add(p);
        }
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.add("touchPoints", points);
        cdp.send("Input.dispatchTouchEvent", o);
    }

    /** What sticks out of the screen sideways, leaving out what is inside a frame that scrolls sideways. */
    static final String OUTSIDE = """
        () => {
          const w = document.documentElement.clientWidth, out = [];
          if (document.documentElement.scrollWidth > w + 1) out.push('page scrolls sideways: ' + document.documentElement.scrollWidth);
          for (const el of document.querySelectorAll('body *')) {
            if (el.closest('svg') && el.tagName.toLowerCase() !== 'svg') continue;
            const r = el.getBoundingClientRect();
            if (r.width < 1 || r.height < 1 || getComputedStyle(el).visibility === 'hidden') continue;
            if (r.right <= w + 1 && r.left >= -1) continue;
            let framed = false;
            for (let p = el.parentElement; p && p !== document.body; p = p.parentElement) {
              const c = getComputedStyle(p), q = p.getBoundingClientRect();
              if (/auto|scroll/.test(c.overflowX) && q.right <= w + 1 && q.left >= -1) { framed = true; break; }
            }
            if (!framed) out.push(el.tagName.toLowerCase() + (el.id ? '#' + el.id : '.' + el.className)
                + ' ' + Math.round(r.left) + '..' + Math.round(r.right));
          }
          return out.slice(0, 6);
        }""";

    /**
     * Texts whose contrast with what is behind them is under 4.5. A disabled control is left out, as the WCAG
     * criterion leaves it out.
     */
    static final String LOW_CONTRAST = """
        () => {
          const parse = s => {
            let m = /rgba?\\(([^)]+)\\)/.exec(s);
            if (m) { const v = m[1].split(/[ ,\\/]+/).filter(Boolean).map(Number); return [v[0], v[1], v[2], v.length > 3 ? v[3] : 1]; }
            m = /color\\(srgb ([^)]+)\\)/.exec(s);
            if (m) { const v = m[1].split(/[ \\/]+/).filter(Boolean).map(Number); return [v[0]*255, v[1]*255, v[2]*255, v.length > 3 ? v[3] : 1]; }
            throw new Error('unknown colour ' + s);
          };
          const over = (a, b) => [0, 1, 2].map(i => a[i] * a[3] + b[i] * (1 - a[3])).concat([1]);
          const lum = c => { const f = c.slice(0, 3).map(v => { v /= 255; return v <= .03928 ? v / 12.92 : Math.pow((v + .055) / 1.055, 2.4); });
            return .2126 * f[0] + .7152 * f[1] + .0722 * f[2]; };
          const ratio = (a, b) => { const x = lum(a), y = lum(b); return (Math.max(x, y) + .05) / (Math.min(x, y) + .05); };
          const chain = el => { const c = []; for (let p = el; p; p = p.parentElement) c.unshift(p); return c; };
          const seen = new Map();
          const judge = (el, text, own) => {
            const r = el.getBoundingClientRect();
            if (r.width < 1 || r.height < 1) return;
            const s = getComputedStyle(el);
            if (s.visibility === 'hidden') return;
            if (el.closest(':disabled')) return;
            let bg = [255, 255, 255, 1], opacity = 1;
            for (const p of chain(el)) {
              const c = getComputedStyle(p);
              opacity *= Number(c.opacity);
              const b = parse(c.backgroundColor);
              bg = over([b[0], b[1], b[2], b[3] * opacity], bg);
            }
            const f = parse(own || s.color);
            const fg = over([f[0], f[1], f[2], f[3] * opacity], bg);
            const k = ratio(fg, bg);
            if (k < 4.5) seen.set(el.tagName.toLowerCase() + (el.id ? '#' + el.id : '.' + String(el.className)),
                k.toFixed(2) + ' "' + text.trim().slice(0, 24) + '"');
          };
          const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
          while (walker.nextNode()) {
            const t = walker.currentNode, el = t.parentElement;
            if (!t.data.trim() || /^(script|style|option|textarea|noscript)$/i.test(el.tagName)) continue;
            judge(el, t.data);
          }
          for (const el of document.querySelectorAll('input:not([type=checkbox]):not([type=radio]):not([type=file]):not([type=hidden]), textarea, select')) {
            judge(el, el.value || el.placeholder || el.id, !el.value && el.placeholder ? getComputedStyle(el, '::placeholder').color : null);
          }
          return Array.from(seen, ([k, v]) => k + ' ' + v);
        }""";

    /**
     * What is wrong with the header of a phone. The title alone may be shortened, with an ellipsis; the gear and the
     * theme's box keep their whole width. The version and the words are left out.
     */
    static final String HEADER_ROW = """
        () => {
          const wrong = [], w = document.documentElement.clientWidth;
          const link = document.querySelector('header a[href="/env-config"]');
          const parts = { logo: document.querySelector('.brand-logo'), title: document.querySelector('.brand-name'),
                          gear: link, theme: document.getElementById('theme-select') };
          const boxes = Object.entries(parts).map(([name, el]) => [name, el, el.getBoundingClientRect()]);
          const middle = r => r.top + r.height / 2;
          const row = middle(parts.theme.getBoundingClientRect());
          let right = 0;
          for (const [name, el, r] of boxes) {
            if (r.width < 1 || r.height < 1) wrong.push(name + ' is not shown');
            if (Math.abs(middle(r) - row) > 8) wrong.push(name + ' is on another row');
            if (r.left < right - 1) wrong.push(name + ' overlaps what is before it');
            if (r.right > w + 1) wrong.push(name + ' sticks out to ' + Math.round(r.right));
            right = r.right;
            if (el.scrollWidth > el.clientWidth + 1 && !(name === 'title' && getComputedStyle(el).textOverflow === 'ellipsis'))
              wrong.push(name + ' is cut off');
          }
          const natural = parts.theme.cloneNode(true);
          natural.removeAttribute('id');
          natural.style.cssText = 'position:absolute; visibility:hidden; font:' + getComputedStyle(parts.theme).font;
          natural.className = parts.theme.className;
          parts.theme.parentElement.append(natural);
          if (parts.theme.getBoundingClientRect().width < natural.getBoundingClientRect().width - 1) wrong.push('theme is shrunk');
          natural.remove();
          if (parts.title.getBoundingClientRect().width < 20) wrong.push('title is squeezed away');
          const g = link.getBoundingClientRect();
          if (g.width < 39.5 || g.height < 39.5) wrong.push('gear is ' + Math.round(g.width) + 'x' + Math.round(g.height));
          if (link.getAttribute('aria-label') !== 'Env Config' || link.title !== 'Env Config') wrong.push('gear is not named');
          if (link.innerText.trim() !== '\\u2699') wrong.push('gear has words: ' + link.innerText.trim());
          if (document.querySelector('.brand-version').getBoundingClientRect().width > 0) wrong.push('version is shown');
          if (/Theme:/.test(document.querySelector('header').innerText)) wrong.push('"Theme:" is shown');
          return wrong;
        }""";

    static final String SMALL_TARGETS = """
        () => Array.from(document.querySelectorAll('button, select, a.btn, a.screen-tab, input:not([type=checkbox]):not([type=file]):not([type=hidden])')).filter(el => {
            const r = el.getBoundingClientRect();
            return r.width > 0 && r.height > 0 && getComputedStyle(el).visibility !== 'hidden' && r.height < 39.5;
          }).map(el => (el.id || el.textContent.trim().slice(0, 20) || el.className) + ' ' + Math.round(el.getBoundingClientRect().height)).slice(0, 6)""";

    static final String SMALL_TEXT_BOXES = """
        () => Array.from(document.querySelectorAll('input:not([type=checkbox]):not([type=hidden]), select, textarea')).filter(el =>
            el.getBoundingClientRect().width > 0 && parseFloat(getComputedStyle(el).fontSize) < 16)
          .map(el => (el.id || el.name || el.className) + ' ' + getComputedStyle(el).fontSize).slice(0, 6)""";

    // --- the portal and its fixtures -------------------------------------------------------------

    static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var files = Files.walk(dir)) {
            for (Path f : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(f);
        }
    }

    static Process startPortal(Path jar, Path home, Path works, Path log, int port, String... properties)
            throws Exception {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.home=" + home, "-Dquarkus.http.port=" + port));
        command.addAll(List.of(properties));
        command.addAll(List.of("-jar", jar.toString()));
        ProcessBuilder pb = new ProcessBuilder(command).directory(works.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        pb.environment().put("HOME", home.toString());
        pb.environment().put("GPU_BROKER_URL", "http://127.0.0.1:29449");
        Process p = pb.start();
        System.out.println("portal on " + port + ", log " + log);
        for (int i = 0; i < 120; i++) {
            if (!p.isAlive()) break;
            try {
                if (rest("GET", port, "/api/status", null).statusCode() == 200) return p;
            } catch (IOException e) {
                // not listening yet
            }
            Thread.sleep(500);
        }
        stop(p);
        throw new IllegalStateException("portal on " + port + " did not start, see " + log);
    }

    /** Stops the portal and what it launched. */
    static void stop(Process p) {
        List<ProcessHandle> children = p.descendants().toList();
        p.destroy();
        children.forEach(ProcessHandle::destroy);
        try {
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static HttpResponse<String> rest(String method, int port, String path, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json");
        b = json == null ? b.method(method, HttpRequest.BodyPublishers.noBody())
                : b.method(method, HttpRequest.BodyPublishers.ofString(json));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Launches the stand-in chat-ui so that the Instances table has a row, and waits for it. */
    static void startInstance() throws Exception {
        String answer = rest("POST", PORT, "/api/tool/" + CHAT_UI + "/launch", "{}").body();
        for (int i = 0; i < 60; i++) {
            if (rest("GET", PORT, "/api/services?name=" + CHAT_UI + "&readyOnly=true", null).body().contains("\"port\"")) return;
            Thread.sleep(500);
        }
        throw new IllegalStateException("the stand-in did not become READY: " + answer);
    }

    static void writeStandIn(Path jar, Path dir) throws Exception {
        Path source = dir.resolve("StandIn.java");
        Files.writeString(source, """
            import com.sun.net.httpserver.HttpServer;
            import java.net.InetSocketAddress;

            public class StandIn {
                public static void main(String[] args) throws Exception {
                    HttpServer s = HttpServer.create(new InetSocketAddress(Integer.getInteger("quarkus.http.port")), 0);
                    s.createContext("/", x -> {
                        byte[] body = ("{\\"summary\\":\\"Reading /home/someone/works/a-project/src/main/java/com/example/"
                                + "averylongpackagename/AnotherVeryLongClassNameWithoutSpaces.java\\",\\"asOf\\":\\"\\"}").getBytes();
                        x.sendResponseHeaders(200, body.length);
                        x.getResponseBody().write(body);
                        x.close();
                    });
                    s.start();
                    System.out.println("stand-in listening");
                }
            }
            """);
        Path classes = Files.createDirectories(dir.resolve("classes"));
        int result = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), source.toString());
        if (result != 0) throw new IllegalStateException("the stand-in did not compile");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "StandIn");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest);
             var files = Files.list(classes)) {
            for (Path f : files.toList()) {
                out.putNextEntry(new JarEntry(f.getFileName().toString()));
                out.write(Files.readAllBytes(f));
                out.closeEntry();
            }
        }
    }

    /** @return the database path, with no {@code .mv.db} extension, as the portal expects it */
    static Path writeConversations(Path dir) throws Exception {
        Path db = dir.resolve("fixture-log");
        Class.forName("org.h2.Driver");
        try (Connection c = DriverManager.getConnection("jdbc:h2:" + db.toAbsolutePath());
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE sessions (id BIGINT PRIMARY KEY, workflow_name VARCHAR, "
                    + "command_line VARCHAR, source_db VARCHAR)");
            s.execute("CREATE TABLE logs (id BIGINT PRIMARY KEY, session_id BIGINT, "
                    + "timestamp TIMESTAMP, node_id VARCHAR, label VARCHAR, action_name VARCHAR, "
                    + "level VARCHAR, message VARCHAR, exit_code INT, duration_ms BIGINT)");
            s.execute("INSERT INTO sessions VALUES (1, 'Alpha', '', 'chat-ui-iolog-28013.mv.db')");
            String filler = "the recorded exchange, one line of it\n".repeat(80)
                    + "/a/very/long/unbroken/path/".repeat(12) + "\n";
            for (int i = 0; i < 24; i++) {
                String said = "haystack entry " + i + " " + filler;
                String message = i % 2 == 0
                        ? "REQUEST: {\"messages\":[{\"role\":\"user\",\"content\":\"what is in the haystack?\"}]}\n"
                                + "RESPONSE: " + said + "\nUSAGE: {\"prompt_tokens\":12}"
                        : "TOOL: write\nINPUT: {\"path\":\"somewhere\"}\nOBSERVATION: " + said;
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO logs (id, session_id, timestamp, label, level, message) VALUES (?, 1, ?, ?, 'INFO', ?)")) {
                    ps.setLong(1, 100 + i);
                    ps.setTimestamp(2, Timestamp.valueOf(java.time.LocalDateTime.of(2026, 9, 9, 10, 0).plusSeconds(i)));
                    ps.setString(3, "turn" + (i / 8 + 1) + "/step" + (i / 2 + 1) + "/" + (i % 2 == 0 ? "llm" : "tool"));
                    ps.setString(4, message);
                    ps.executeUpdate();
                }
            }
        }
        return db.toAbsolutePath();
    }
}
