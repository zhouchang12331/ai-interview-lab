package cn.interviewlab;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

final class MarkdownSections {
    record Section(String path, String body) {}

    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})(?:[ \t]+(.*?)|[ \t]*)$");
    private static final Pattern UNDERLINE = Pattern.compile("^ {0,3}(=+|-+)[ \t]*$");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");
    private MarkdownSections() {}

    static List<Section> parse(String markdown) {
        var sections = new ArrayList<Section>();
        var headings = new String[6];
        var body = new StringBuilder();
        String[] lines = markdown.split("\\R", -1);
        String path = "";
        String openFence = null;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            var fence = FENCE.matcher(line);
            if (fence.matches()) {
                String marker = fence.group(1);
                if (openFence == null) {
                    openFence = marker;
                } else if (marker.charAt(0) == openFence.charAt(0) && marker.length() >= openFence.length()
                        && fence.group(2).isBlank()) {
                    openFence = null;
                }
                body.append(line).append('\n');
                continue;
            }
            if (openFence == null) {
                var heading = HEADING.matcher(line);
                if (heading.matches() && heading.group(2) != null) {
                    flush(sections, path, body);
                    path = update(headings, heading.group(1).length(),
                            heading.group(2).replaceFirst("[ \t]+#+[ \t]*$", ""));
                    continue;
                }
                if (i + 1 < lines.length && !line.isBlank() && !Character.isWhitespace(line.charAt(0))
                        && (i == 0 || lines[i - 1].isBlank() || body.isEmpty())) {
                    var underline = UNDERLINE.matcher(lines[i + 1]);
                    if (underline.matches()) {
                        flush(sections, path, body);
                        path = update(headings, underline.group(1).startsWith("=") ? 1 : 2, line);
                        i++;
                        continue;
                    }
                }
            }
            body.append(line).append('\n');
        }
        flush(sections, path, body);
        return sections;
    }

    private static String update(String[] headings, int level, String name) {
        headings[level - 1] = name.strip();
        for (int index = level; index < headings.length; index++) {
            headings[index] = null;
        }
        var path = new ArrayList<String>();
        for (String heading : headings) {
            if (heading != null && !heading.isBlank()) {
                path.add(heading);
            }
        }
        return KnowledgeRetrievalService.compact(String.join(" / ", path), 200);
    }

    private static void flush(List<Section> sections, String path, StringBuilder body) {
        if (!body.toString().isBlank()) {
            sections.add(new Section(path, body.toString().strip()));
        }
        body.setLength(0);
    }
}
