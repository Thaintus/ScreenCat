package com.dubbo.cast;

import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Built privately; a session is published only after the whole media playlist parses. */
final class HlsPlaylist {
    static final class Segment {
        final String url, key, iv;
        final long sequence;
        Segment(String url, String key, String iv, long sequence) {
            this.url = url;
            this.key = key;
            this.iv = iv;
            this.sequence = sequence;
        }
    }
    final List<Segment> segments = new ArrayList<>();
    final String source;
    final int id;
    String variant = "";
    String text;
    int weight;

    HlsPlaylist(String source, int id) {
        this.source = source;
        this.id = id;
    }

    void load(RelayHttp http, int port) throws IOException {
        String url = source;
        for (int depth = 0; depth < 4; depth++) {
            RelayHttp.Body in = http.open(url,null,false);
            url = in.connection.getURL().toString();
            String body = new String(RelayHttp.read(in, 512 * 1024), "UTF-8");
            if (body.startsWith("\ufeff")) body = body.substring(1);
            if (!body.startsWith("#EXTM3U")) throw new IOException("bad playlist");
            String[] lines = body.split("\r?\n");
            String child = select(lines);
            if (child == null) {
                rewrite(lines, url, port);
                return;
            }
            url = resolve(url, child);
        }
        throw new IOException("master nesting");
    }

    private static final Pattern BW = Pattern.compile("(?:[:,])\\s*BANDWIDTH=(\\d+)");
    private static final Pattern RES = Pattern.compile("(?:[:,])\\s*RESOLUTION=(\\d+)x(\\d+)");
    private static final Pattern AUDIO_ONLY = Pattern.compile("[:,]\\s*CODECS=\"\\s*(?:mp4a|ac-3|ec-3|opus|flac|alac)[^,\"]*\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern VIDEO = Pattern.compile("[:,]\\s*CODECS=\"[^\"]*(?:avc[13]|hev1|hvc1|vp09|av01)", Pattern.CASE_INSENSITIVE);
    private String select(String[] lines) throws IOException {
        long best = -1;
        int priority = -1;
        String pick = null;
        boolean master = false;
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (!l.startsWith("#EXT-X-STREAM-INF:")) continue;
            master = true;
            Matcher m = BW.matcher(l), r = RES.matcher(l);
            long bw = m.find() ? Long.parseLong(m.group(1)) : 0;
            int width = r.find() ? Integer.parseInt(r.group(1)) : 0;
            int height = width > 0 ? Integer.parseInt(r.group(2)) : 0;
            boolean fits = width <= 1920 && height <= 1080 && bw <= 12000000L;
            // Known video first; metadata-poor variants remain playable as a fallback.
            int rank = AUDIO_ONLY.matcher(l).find() ? 0 : !fits ? 1
                    : height > 0 ? 4 : VIDEO.matcher(l).find() ? 3 : 2;
            String desc = (height > 0 ? height + "p" : "?") + "@" + bw / 1000 + "k";
            for (int j = i + 1; j < lines.length; j++) {
                String u = lines[j].trim();
                if (u.startsWith("#EXT-X-STREAM-INF:")) break;
                if (u.isEmpty() || u.startsWith("#")) continue;
                if (rank > priority || (rank == priority && (rank == 1 ? bw < best : bw > best))) {
                    priority = rank;
                    best = bw;
                    pick = u;
                    variant = desc + (rank > 1 ? " fit" : " fallback");
                }
                break;
            }
        }
        if (master && pick == null) throw new IOException("no variant");
        return pick;
    }

    private static String resolve(String base, String uri) throws IOException {
        URL resolved = new URL(new URL(base), uri);
        if (!"http".equals(resolved.getProtocol()) && !"https".equals(resolved.getProtocol())) {
            throw new IOException("bad HLS scheme");
        }
        return resolved.toString();
    }

    private static final Pattern URI = Pattern.compile("([:,]\\s*URI=\")([^\"]+)\"");
    private static final Pattern IV = Pattern.compile("[:,]\\s*IV=\"?(?:0[xX])?([0-9a-fA-F]{1,32})\"?(?:,|$)");
    private static final Pattern AES = Pattern.compile("[:,]\\s*METHOD=AES-128(?:,|$)");
    private void rewrite(String[] lines, String base, int port) throws IOException {
        String key = null, iv = null;
        long seq = 0;
        StringBuffer sb = new StringBuffer();
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                seq = Long.parseLong(line.substring(line.indexOf(':') + 1).trim());
            }
            if (line.startsWith("#EXT-X-KEY:")) {
                key = iv = null;
                if (AES.matcher(line).find()) {
                    Matcher uri = URI.matcher(line), v = IV.matcher(line);
                    if (!uri.find()) throw new IOException("missing key URI");
                    key = resolve(base, uri.group(2));
                    if (v.find()) iv = v.group(1);
                    else if (line.contains("IV=")) throw new IOException("bad IV");
                    continue;
                }
            }
            if (line.startsWith("#")) {
                Matcher m = URI.matcher(line);
                while (m.find()) {
                    String url = Relay.localUrl(port, resolve(base, m.group(2)));
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + url + "\""));
                }
                m.appendTail(sb);
                sb.append('\n');
            } else {
                String absolute = resolve(base, line);
                weight += 128 + 2 * (absolute.length() + (key == null ? 0 : key.length()));
                sb.append("http://127.0.0.1:").append(port).append("/s/").append(id)
                        .append('/').append(segments.size()).append(".ts\n");
                segments.add(new Segment(absolute, key, iv, seq++));
            }
            if (weight + 2 * sb.length() > 4 * 1024 * 1024) throw new IOException("playlist too large");
        }
        text = sb.toString();
        weight += 2 * text.length();
    }
}
