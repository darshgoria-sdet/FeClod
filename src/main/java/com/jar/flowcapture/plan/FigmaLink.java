package com.jar.flowcapture.plan;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * What a pasted Figma URL points at: a file, and the frame or section inside it.
 *
 * The node is required. A whole Figma file is every exploration, archive page and component
 * library the team ever made, and reading it would cost more than the PRD and every case put
 * together. "Copy link to selection" on the feature's section gives exactly the part that matters.
 */
public record FigmaLink(String fileKey, String nodeId) {

    /** Several links, one per line (or separated by spaces): a feature's design is often split across sections. */
    public static java.util.List<FigmaLink> parseAll(String text) {
        if (text == null || text.isBlank()) return java.util.List.of();
        java.util.List<FigmaLink> links = new java.util.ArrayList<>();
        for (String one : text.trim().split("\\s+")) {
            FigmaLink link = parse(one);
            if (!links.contains(link)) links.add(link);
        }
        return links;
    }

    public static FigmaLink parse(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("Paste a Figma link");
        }
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("That is not a link: " + url);
        }
        if (uri.getHost() == null || !uri.getHost().endsWith("figma.com")) {
            throw new IllegalArgumentException("That is not a Figma link: " + url);
        }
        String[] parts = uri.getPath().split("/");
        String fileKey = null;
        for (int i = 0; i < parts.length - 1; i++) {
            if (parts[i].equals("design") || parts[i].equals("file") || parts[i].equals("proto")) {
                fileKey = parts[i + 1];
                break;
            }
        }
        if (fileKey == null || fileKey.isBlank()) {
            throw new IllegalArgumentException("Could not find the file in that Figma link: " + url);
        }
        String nodeId = null;
        String query = uri.getRawQuery();
        if (query != null) {
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && pair.substring(0, eq).equals("node-id")) {
                    nodeId = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                }
            }
        }
        if (nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("That link is to the whole file. In Figma, select the feature's "
                    + "frame or section, then right-click > Copy link to selection.");
        }
        // The browser writes 6221-140727; the API wants 6221:140727.
        return new FigmaLink(fileKey, nodeId.replace('-', ':'));
    }
}
