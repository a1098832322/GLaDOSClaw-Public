package com.zl.ai.gladosclaw.capability;

import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.SessionMetadata;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Local deterministic scoring: no LLM call and no message content leaves the process. */
public final class CapabilityPackRecommender {
    public record Attachment(String name, String type) {
        public Attachment {
            name = name == null ? "" : name;
            type = type == null ? "" : type;
        }
    }

    public record Recommendation(CapabilityPack.Loaded pack, int score, List<String> reasons) {
        public Recommendation {
            reasons = List.copyOf(reasons);
        }
    }

    public List<Recommendation> recommend(CapabilityPackService service, String text,
                                          List<Attachment> attachments, String sessionKey) {
        if (service == null || sessionKey == null || !sessionKey.startsWith("web:")) return List.of();
        String current = text == null ? "" : text.toLowerCase(Locale.ROOT);
        List<Attachment> files = attachments == null ? List.of() : attachments;
        String attachmentText = files.stream().map(file -> file.name() + " " + file.type())
                .reduce("", (left, right) -> left + " " + right).toLowerCase(Locale.ROOT);
        String haystack = current + attachmentText;
        var session = service.getSessions().getOrCreate(sessionKey);
        SessionMetadata metadata = session.getMetadata();
        Set<String> enabled = new HashSet<>();
        if (metadata != null) metadata.getCapabilityPacks().forEach(binding -> enabled.add(binding.getId()));
        enabled.addAll(service.getConfig().getCapabilityPacks().getDefaults());
        Set<String> dismissed = new HashSet<>(service.getConfig().getCapabilityPacks().getDismissed());
        if (metadata != null) dismissed.addAll(metadata.getDismissedCapabilityPacks());
        String recent = recentUserMessages(service.getSessions().getHistory(sessionKey)).stream()
                .map(message -> message.getContent() == null ? "" : message.getContent())
                .reduce("", (left, right) -> left + " " + right).toLowerCase(Locale.ROOT);

        List<Recommendation> candidates = new ArrayList<>();
        for (CapabilityPack.Loaded pack : service.getRegistry().list()) {
            var manifest = pack.manifest();
            if (!"published".equals(manifest.getStatus()) || enabled.contains(manifest.getId())
                    || dismissed.contains(manifest.getId()) || enabled.size() >= 3) continue;
            int score = 0;
            List<String> reasons = new ArrayList<>();
            var triggers = manifest.getTriggers();
            if (triggers == null) continue;
            int keywordHits = 0;
            List<String> keywords = new ArrayList<>();
            if (triggers.getKeywords() != null) {
                if (triggers.getKeywords().get("zh") != null) keywords.addAll(triggers.getKeywords().get("zh"));
                if (triggers.getKeywords().get("en") != null) keywords.addAll(triggers.getKeywords().get("en"));
            }
            for (String keyword : keywords) {
                if (keyword != null && !keyword.isBlank() && haystack.contains(keyword.toLowerCase(Locale.ROOT))) {
                    if (keywordHits < 3) reasons.add("匹配“" + keyword + "”");
                    keywordHits++;
                }
            }
            score += Math.min(3, keywordHits);
            if (triggers.getPatterns() != null) {
                for (String expression : triggers.getPatterns()) {
                    try {
                        if (Pattern.compile(expression, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                                .matcher(haystack).find()) {
                            score += 2;
                            reasons.add("检测到相关文件或格式");
                            break;
                        }
                    } catch (PatternSyntaxException ignored) {
                        // Validator rejects this pack; keep malformed local input non-fatal.
                    }
                }
            }
            if (!files.isEmpty()) {
                for (Attachment file : files) {
                    String extension = extension(file.name());
                    boolean relevant = switch (manifest.getId()) {
                        case "office" -> Set.of("docx", "xlsx", "pptx", "pdf").contains(extension)
                                || file.type().contains("officedocument");
                        case "modeling-3d" -> Set.of("blend", "stl", "obj", "fbx", "gltf", "glb").contains(extension);
                        case "image-gen" -> file.type().startsWith("image/")
                                || Set.of("png", "jpg", "jpeg", "webp").contains(extension);
                        case "video-gen" -> file.type().startsWith("video/")
                                || Set.of("mp4", "mov", "webm").contains(extension);
                        default -> false;
                    };
                    if (relevant) {
                        score += 2;
                        reasons.add("检测到 ." + extension + " 附件");
                        break;
                    }
                }
            }
            if (!recent.isBlank() && !current.isBlank() && !current.equals(recent)
                    && keywords.stream().filter(keyword -> keyword != null && !keyword.isBlank())
                    .anyMatch(keyword -> recent.contains(keyword.toLowerCase(Locale.ROOT)))) {
                score++;
                reasons.add("最近对话有相关任务");
            }
            if (triggers.getNegative() != null) {
                for (String negative : triggers.getNegative()) {
                    if (negative != null && !negative.isBlank() && haystack.contains(negative.toLowerCase(Locale.ROOT))) {
                        score -= 2;
                        break;
                    }
                }
            }
            if (score >= triggers.getMinScore()) {
                candidates.add(new Recommendation(pack, score, reasons.stream().distinct().limit(3).toList()));
            }
        }
        return candidates.stream()
                .sorted(Comparator.comparingInt(Recommendation::score).reversed()
                        .thenComparing(candidate -> candidate.pack().manifest().getId()))
                .limit(2).toList();
    }

    private static List<com.zl.ai.gladosclaw.providers.Message> recentUserMessages(
            List<com.zl.ai.gladosclaw.providers.Message> history) {
        List<com.zl.ai.gladosclaw.providers.Message> recent = new ArrayList<>();
        for (int index = history.size() - 1; index >= 0 && recent.size() < 3; index--) {
            if ("user".equals(history.get(index).getRole())) recent.add(history.get(index));
        }
        return recent;
    }

    private static String extension(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
