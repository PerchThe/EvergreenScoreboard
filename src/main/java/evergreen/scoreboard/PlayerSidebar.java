package evergreen.scoreboard;

import static evergreen.scoreboard.ScoreboardSettings.BOTTOM_DIVIDER;
import static evergreen.scoreboard.ScoreboardSettings.TOP_DIVIDER;

import evergreen.scoreboard.ScoreboardSettings.Module;
import evergreen.scoreboard.ScoreboardSettings.SidebarText;
import io.papermc.paper.scoreboard.numbers.NumberFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Score;
import org.bukkit.scoreboard.Scoreboard;

final class PlayerSidebar {
    static final int SIDEBAR_ROWS = 15;

    record Rendered(Component title, List<Component> rows) {}

    private Scoreboard previous;
    private final Scoreboard scoreboard;
    private final Objective objective;
    private final boolean alt;
    private final Component[] displayed = new Component[SIDEBAR_ROWS];
    private Component displayedTitle;
    private Map<String, Module> selection;
    private SidebarColor color;
    private boolean visible;
    private boolean showOptions;
    private int usedRows;

    // Per-sidebar render cache: skips hex regex, Adventure deserialization, and width math when resolved text is unchanged.
    private SidebarText cachedTextSource;
    private String coloredTitleTemplate;
    private String coloredTopSepTemplate;
    private String coloredBottomSepTemplate;
    private String coloredOptionsTemplate;
    private String[] contentTemplates;
    private int[] topDividerIndices;
    private int[] bottomDividerIndices;
    private int totalRowCount;
    private int optionsRowIndex = -1;

    private String lastTitleText;
    private Component cachedTitleComponent;
    private int cachedTitleWidth;

    private final String[] lastRowText = new String[SIDEBAR_ROWS];
    private final Component[] cachedRowComponents = new Component[SIDEBAR_ROWS];
    private final int[] cachedRowWidths = new int[SIDEBAR_ROWS];

    private String lastOptionsText;
    private Component cachedOptionsComponent;
    private int cachedOptionsWidth;

    private String lastTopSepText;
    private Component cachedTopSepPattern;
    private String lastBottomSepText;
    private Component cachedBottomSepPattern;
    private int lastSeparatorWidth = -1;
    private Component cachedFittedTopSep;
    private Component cachedFittedBottomSep;

    PlayerSidebar(Scoreboard scoreboard, Map<String, Module> selection, SidebarColor color, boolean visible, boolean showOptions, boolean alt) {
        this.scoreboard = scoreboard;
        this.alt = alt;
        this.color = color;
        this.visible = visible;
        this.showOptions = showOptions;
        this.objective = scoreboard.registerNewObjective("evergreen_sb", Criteria.DUMMY, Component.empty());
        objective.numberFormat(NumberFormat.blank());
        objective.setDisplaySlot(DisplaySlot.SIDEBAR);
        select(selection);
    }

    void select(Map<String, Module> selection) {
        this.selection = selection;
        this.usedRows = selection.values().stream().mapToInt(Module::rows).sum();
        invalidateRenderCache();
    }

    Map<String, Module> selection() {
        return selection;
    }

    int usedRows() {
        return usedRows;
    }

    SidebarColor color() {
        return color;
    }

    void setColor(SidebarColor color) {
        this.color = color;
        invalidateRenderCache();
    }

    boolean visible() {
        return visible;
    }

    boolean alt() {
        return alt;
    }

    void setVisible(boolean visible) {
        this.visible = visible;
    }

    boolean showOptions() {
        return showOptions;
    }

    void setShowOptions(boolean showOptions) {
        this.showOptions = showOptions;
        invalidateRenderCache();
    }

    boolean isShowing(Player player) {
        return player.getScoreboard().equals(scoreboard);
    }

    Scoreboard scoreboard() {
        return scoreboard;
    }

    void show(Player player) {
        if (!isShowing(player)) {
            previous = player.getScoreboard();
            player.setScoreboard(scoreboard);
        }
    }

    void restore(Player player) {
        if (isShowing(player)) {
            Scoreboard target = previous != null ? previous : player.getServer().getScoreboardManager().getMainScoreboard();
            player.setScoreboard(target);
        }
    }

    private void invalidateRenderCache() {
        cachedTextSource = null;
        lastTitleText = null;
        cachedTitleComponent = null;
        cachedTitleWidth = 0;
        Arrays.fill(lastRowText, null);
        Arrays.fill(cachedRowComponents, null);
        Arrays.fill(cachedRowWidths, 0);
        lastOptionsText = null;
        cachedOptionsComponent = null;
        cachedOptionsWidth = 0;
        lastTopSepText = null;
        cachedTopSepPattern = null;
        lastBottomSepText = null;
        cachedBottomSepPattern = null;
        lastSeparatorWidth = -1;
        cachedFittedTopSep = null;
        cachedFittedBottomSep = null;
    }

    private void ensureLayoutCompiled(SidebarText text) {
        if (cachedTextSource == text) {
            return;
        }
        invalidateRenderCache();
        cachedTextSource = text;

        String mainColor = color.legacy();
        String accentColor = color.accentLegacy();
        coloredTitleTemplate = applyColors(text.title(), mainColor, accentColor);
        coloredTopSepTemplate = applyColors(text.topSeparator(), mainColor, accentColor);
        coloredBottomSepTemplate = applyColors(text.bottomSeparator(), mainColor, accentColor);
        coloredOptionsTemplate = (!showOptions || text.optionsLine() == null)
                ? null
                : applyColors(text.optionsLine(), mainColor, accentColor);

        String[] templates = new String[SIDEBAR_ROWS];
        int[] topDivs = new int[SIDEBAR_ROWS];
        int[] bottomDivs = new int[SIDEBAR_ROWS];
        int topDivCount = 0;
        int bottomDivCount = 0;

        int idx = 1; // index 0 is always topSeparator
        if (selection.isEmpty()) {
            for (String line : text.emptyLines()) {
                templates[idx++] = applyColors(line, mainColor, accentColor);
            }
        } else {
            for (Module module : selection.values()) {
                for (String line : module.lines()) {
                    switch (line) {
                        case TOP_DIVIDER -> {
                            topDivs[topDivCount++] = idx++;
                        }
                        case BOTTOM_DIVIDER -> {
                            bottomDivs[bottomDivCount++] = idx++;
                        }
                        default -> {
                            templates[idx++] = applyColors(line, mainColor, accentColor);
                        }
                    }
                }
            }
        }
        // Bottom separator goes at idx
        bottomDivs[bottomDivCount++] = idx++;
        if (coloredOptionsTemplate != null) {
            optionsRowIndex = idx++;
        } else {
            optionsRowIndex = -1;
        }

        contentTemplates = templates;
        topDividerIndices = Arrays.copyOf(topDivs, topDivCount);
        bottomDividerIndices = Arrays.copyOf(bottomDivs, bottomDivCount);
        totalRowCount = idx;
    }

    private static String applyColors(String template, String mainColor, String accentColor) {
        return template.replace("<color>", mainColor).replace("<color-accent>", accentColor);
    }

    void refresh(SidebarText text, Function<String, Component> render) {
        Rendered sidebar = render(text, selection.values(), color, showOptions, render);
        applyRendered(sidebar.title(), sidebar.rows());
    }

    void refreshCached(SidebarText text, Function<String, String> resolveText, Function<String, Component> parseComponent) {
        ensureLayoutCompiled(text);

        String titleText = resolveText.apply(coloredTitleTemplate);
        if (!titleText.equals(lastTitleText)) {
            cachedTitleComponent = parseComponent.apply(titleText);
            cachedTitleWidth = SidebarTextWidth.width(cachedTitleComponent);
            lastTitleText = titleText;
        }

        int contentWidth = 0;
        int contentLimit = optionsRowIndex >= 0 ? optionsRowIndex - 1 : totalRowCount - 1;
        for (int i = 1; i < contentLimit; i++) {
            String tpl = contentTemplates[i];
            if (tpl == null) {
                continue; // divider slot
            }
            String resolved = resolveText.apply(tpl);
            if (!resolved.equals(lastRowText[i])) {
                Component comp = parseComponent.apply(resolved);
                cachedRowComponents[i] = comp;
                cachedRowWidths[i] = SidebarTextWidth.width(comp);
                lastRowText[i] = resolved;
            }
            if (cachedRowWidths[i] > contentWidth) {
                contentWidth = cachedRowWidths[i];
            }
        }

        if (coloredOptionsTemplate != null) {
            String optText = resolveText.apply(coloredOptionsTemplate);
            if (!optText.equals(lastOptionsText)) {
                cachedOptionsComponent = parseComponent.apply(optText);
                cachedOptionsWidth = SidebarTextWidth.width(cachedOptionsComponent);
                lastOptionsText = optText;
            }
            if (contentWidth == 0 && selection.isEmpty()) {
                contentWidth = cachedOptionsWidth;
            }
        }

        int separatorWidth = Math.max(contentWidth, cachedTitleWidth);
        String topSepText = resolveText.apply(coloredTopSepTemplate);
        boolean topPatternChanged = !topSepText.equals(lastTopSepText);
        if (topPatternChanged) {
            cachedTopSepPattern = parseComponent.apply(topSepText);
            lastTopSepText = topSepText;
        }
        String bottomSepText = resolveText.apply(coloredBottomSepTemplate);
        boolean bottomPatternChanged = !bottomSepText.equals(lastBottomSepText);
        if (bottomPatternChanged) {
            cachedBottomSepPattern = parseComponent.apply(bottomSepText);
            lastBottomSepText = bottomSepText;
        }

        if (separatorWidth != lastSeparatorWidth || topPatternChanged) {
            cachedFittedTopSep = SidebarTextWidth.fitSeparator(cachedTopSepPattern, separatorWidth);
        }
        if (separatorWidth != lastSeparatorWidth || bottomPatternChanged) {
            cachedFittedBottomSep = SidebarTextWidth.fitSeparator(cachedBottomSepPattern, separatorWidth);
        }
        lastSeparatorWidth = separatorWidth;

        cachedRowComponents[0] = cachedFittedTopSep;
        for (int divIdx : topDividerIndices) {
            cachedRowComponents[divIdx] = cachedFittedTopSep;
        }
        for (int divIdx : bottomDividerIndices) {
            cachedRowComponents[divIdx] = cachedFittedBottomSep;
        }
        if (optionsRowIndex >= 0) {
            cachedRowComponents[optionsRowIndex] = cachedOptionsComponent;
        }

        if (!cachedTitleComponent.equals(displayedTitle)) {
            objective.displayName(cachedTitleComponent);
            displayedTitle = cachedTitleComponent;
        }
        for (int i = 0; i < totalRowCount; i++) {
            Component row = cachedRowComponents[i];
            if (!row.equals(displayed[i])) {
                Score score = objective.getScore("evergreen_row_" + i);
                score.customName(row);
                if (displayed[i] == null) {
                    score.setScore(SIDEBAR_ROWS - i);
                }
                displayed[i] = row;
            }
        }
        for (int i = totalRowCount; i < displayed.length && displayed[i] != null; i++) {
            objective.getScore("evergreen_row_" + i).resetScore();
            displayed[i] = null;
        }
    }

    private void applyRendered(Component title, List<Component> rows) {
        if (!title.equals(displayedTitle)) {
            objective.displayName(title);
            displayedTitle = title;
        }

        for (int i = 0; i < rows.size(); i++) {
            Component row = rows.get(i);
            if (!row.equals(displayed[i])) {
                Score score = objective.getScore("evergreen_row_" + i);
                score.customName(row);
                if (displayed[i] == null) {
                    score.setScore(SIDEBAR_ROWS - i);
                }
                displayed[i] = row;
            }
        }
        for (int i = rows.size(); i < displayed.length && displayed[i] != null; i++) {
            objective.getScore("evergreen_row_" + i).resetScore();
            displayed[i] = null;
        }
    }

    static Rendered render(SidebarText text, Collection<Module> selection, SidebarColor color,
                           Function<String, Component> render) {
        return render(text, selection, color, true, render);
    }

    static Rendered render(SidebarText text, Collection<Module> selection, SidebarColor color,
                           boolean showOptions, Function<String, Component> render) {
        Function<String, Component> renderColored = line ->
                render.apply(line.replace("<color>", color.legacy()).replace("<color-accent>", color.accentLegacy()));
        Component title = renderColored.apply(text.title());
        List<Component> rows = new ArrayList<>(SIDEBAR_ROWS);
        List<Integer> topDividers = new ArrayList<>();
        List<Integer> bottomDividers = new ArrayList<>();
        rows.add(Component.empty());
        if (selection.isEmpty()) {
            for (String line : text.emptyLines()) {
                rows.add(renderColored.apply(line));
            }
        } else {
            for (Module module : selection) {
                for (String line : module.lines()) {
                    switch (line) {
                        case TOP_DIVIDER -> {
                            topDividers.add(rows.size());
                            rows.add(Component.empty());
                        }
                        case BOTTOM_DIVIDER -> {
                            bottomDividers.add(rows.size());
                            rows.add(Component.empty());
                        }
                        default -> rows.add(renderColored.apply(line));
                    }
                }
            }
        }
        int contentWidth = 0;
        for (int i = 1; i < rows.size(); i++) {
            contentWidth = Math.max(contentWidth, SidebarTextWidth.width(rows.get(i)));
        }
        Component options = (!showOptions || text.optionsLine() == null) ? null : renderColored.apply(text.optionsLine());
        if (options != null && contentWidth == 0 && selection.isEmpty()) {
            contentWidth = SidebarTextWidth.width(options);
        }
        int separatorWidth = Math.max(contentWidth, SidebarTextWidth.width(title));
        Component topSeparator = SidebarTextWidth.fitSeparator(renderColored.apply(text.topSeparator()), separatorWidth);
        Component bottomSeparator = SidebarTextWidth.fitSeparator(renderColored.apply(text.bottomSeparator()), separatorWidth);
        rows.set(0, topSeparator);
        topDividers.forEach(index -> rows.set(index, topSeparator));
        bottomDividers.forEach(index -> rows.set(index, bottomSeparator));
        rows.add(bottomSeparator);
        if (options != null) {
            rows.add(options);
        }
        return new Rendered(title, rows);
    }
}
