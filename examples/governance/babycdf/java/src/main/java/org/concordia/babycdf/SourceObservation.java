// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Public, unverified source evidence. Never an agenda authorization. */
public record SourceObservation(long number, Kind kind, String url, String title, String bodySha256,
        String state, Instant updatedAt, Instant observedAt, Long parentPR, String linkEvidence,
        boolean merged, String observedDigest, boolean truncated) {
    public enum Kind { PROPOSAL, MILESTONE }
    private static final String WEB="https://github.com/canton-foundation/canton-dev-fund/";
    private static final String NUMBER="([1-9][0-9]{0,17})";
    private static final Pattern MILESTONE=Pattern.compile("^.+ #"+NUMBER+" - Milestone [0-9]+: .+$");
    private static final Pattern LEGACY_MILESTONE=Pattern.compile("^.+? #?"+NUMBER+" Milestone [0-9]+(?:: .+)?$");
    private static final Pattern MILESTONE_MENTION=Pattern.compile("(?i)\\bmilestone\\b");
    private static final Pattern TRAILER=Pattern.compile("_Originally posted by @[^\\s]+ in ([^\\s_]+)_");
    private static final Pattern FINAL_TRAILER=Pattern.compile(TRAILER.pattern()+"\\s*\\z");
    private static final Pattern TRAILER_URL=Pattern.compile(Pattern.quote(WEB+"issues/")+NUMBER+"#issuecomment-[0-9]{1,20}");
    public static final String TITLE_UNRECOGNIZED="milestone_title_unrecognized";
    public static final String PARENT_MISMATCH="milestone_parent_mismatch";
    public static final String TRAILER_MISSING="milestone_parent_trailer_missing";
    public static final String PARENT_SELF="milestone_parent_self";
    public static final String PARENT_CHANGED="milestone_parent_changed";
    /** Null means an ordinary issue; otherwise exactly one of parent or rejection is set. */
    record MilestoneLink(Long parent,String evidence,String rejection) { }
    static MilestoneLink milestoneLink(long number,String title,String body) {
        if(!MILESTONE_MENTION.matcher(title).find()) return null;
        int count=0;
        for(var trailers=TRAILER.matcher(body);trailers.find();) count++;
        var last=FINAL_TRAILER.matcher(body);
        String trailer=count==1 && last.find()?last.group(1):null;
        var url=trailer==null?null:TRAILER_URL.matcher(trailer);
        Long linked=url!=null && url.matches()?Long.valueOf(url.group(1)):null;
        var current=MILESTONE.matcher(title);
        MilestoneLink link;
        if(current.matches()) {
            long parent=Long.parseLong(current.group(1));
            link=linked!=null && linked!=parent?new MilestoneLink(null,"",PARENT_MISMATCH)
                    :new MilestoneLink(parent,"title convention: "+title,null);
        } else {
            var legacy=LEGACY_MILESTONE.matcher(title);
            if(!legacy.matches()) link=new MilestoneLink(null,"",TITLE_UNRECOGNIZED);
            else if(linked==null) link=new MilestoneLink(null,"",TRAILER_MISSING);
            else if(linked!=Long.parseLong(legacy.group(1))) link=new MilestoneLink(null,"",PARENT_MISMATCH);
            else link=new MilestoneLink(linked,"body trailer: "+trailer+"; title: "+title,null);
        }
        return link.parent()!=null && link.parent()==number?new MilestoneLink(null,"",PARENT_SELF):link;
    }
    /** Stable parent-resolution reason for a milestone-titled issue, or null. */
    public static String milestoneRejection(JsonNode row) {
        if(!row.isObject() || row.has("pull_request") || !row.path("title").isTextual() || !row.path("number").canConvertToLong()) return null;
        var link=milestoneLink(row.get("number").longValue(),row.get("title").textValue(),row.path("body").isTextual()?row.get("body").textValue():"");
        return link==null?null:link.rejection();
    }
    static String unresolvedSummary(String prefix,Map<Long,String> unresolved) {
        return milestoneSummary(prefix,"observed unresolved",unresolved);
    }

    static String rejectionSummary(String prefix,Map<Long,String> rejected) {
        return milestoneSummary(prefix,"rejected",rejected);
    }

    private static String milestoneSummary(String prefix,String outcome,Map<Long,String> candidates) {
        Map<String,List<Long>> byReason=new TreeMap<>();
        candidates.forEach((number,reason)->byReason.computeIfAbsent(reason,r->new ArrayList<>()).add(number));
        StringBuilder line=new StringBuilder(prefix).append(" milestone candidates ").append(outcome).append('=').append(candidates.size());
        byReason.forEach((reason,numbers)->line.append(' ').append(reason).append('=').append(numbers.size())
                .append(numbers.stream().map(n->"#"+n).collect(Collectors.joining(",","[","]"))));
        return line.toString();
    }
    public SourceObservation {
        if(number<1 || kind==null || !url.equals(WEB+(kind==Kind.PROPOSAL?"pull/":"issues/")+number)
                || title.isEmpty() || title.length()>512 || !bodySha256.matches("[0-9a-f]{64}") || linkEvidence.length()>4096
                || !java.util.Set.of("open","closed").contains(state) || updatedAt==null || observedAt==null
                || updatedAt.isAfter(observedAt) || (parentPR!=null && (parentPR<1 || parentPR==number || kind!=Kind.MILESTONE))
                || !observedDigest.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("invalid source observation");
    }
    /** Null means an explicitly excluded PR mirror or ordinary issue, not a malformed record. */
    public static SourceObservation parse(JsonNode row,boolean pulls,Instant observedAt) throws IOException {
        try {
            if(!row.isObject()) throw new IllegalArgumentException();
            if(!pulls && row.has("pull_request")) return null;
            var n=row.get("number");
            if(n==null || !n.isIntegralNumber() || !n.canConvertToLong() || n.longValue()<1) throw new IllegalArgumentException();
            String title=text(row,"title"), url=text(row,"html_url"), state=text(row,"state");
            String body;
            if(!row.has("body")) throw new IllegalArgumentException();
            body=row.get("body").isNull()?"":text(row,"body");
            Instant updated=Instant.parse(text(row,"updated_at"));
            Long parent=null; String evidence="";
            if(!pulls) {
                var link=milestoneLink(n.longValue(),title,body);
                if(link==null) return null;
                parent=link.parent();
                evidence=link.evidence();
            }
            boolean merged=false;
            if(pulls) {
                if(!row.has("merged_at")) throw new IllegalArgumentException();
                if(!row.get("merged_at").isNull()) {
                    Instant merge=Instant.parse(text(row,"merged_at"));
                    if(merge.isAfter(observedAt) || !state.equals("closed")) throw new IllegalArgumentException();
                    merged=true;
                }
            }
            // Raw body exists only within this discovery frame; retain its byte hash only.
            SourceObservationCanonical.quote(body); // Reject unpaired surrogates before UTF-8 encoding.
            if(evidence.length()>4096) throw new IllegalArgumentException();
            String digest=hash(body);
            return new SourceObservation(n.longValue(),pulls?Kind.PROPOSAL:Kind.MILESTONE,url,title,
                    hash(body),state,updated,observedAt,parent,evidence,false,digest,false);
        } catch(RuntimeException e) { throw new IOException("invalid source record; page not committed"); }
    }
    private static String text(JsonNode row,String key) {
        var v=row.get(key); if(v==null || !v.isTextual()) throw new IllegalArgumentException(); return v.textValue();
    }
    /** Content comparison at initial lineage; receipt time is never content. */
    public String fingerprint() { return fingerprint(1,null); }
    public String fingerprint(long version,String previousDigest) {
        return hash(SourceObservationCanonical.serialize(SourceCatalogueCodec.REPOSITORY,number,
                kind==Kind.PROPOSAL?"proposal":"milestone",title,url,bodySha256,state,updatedAt,
                parentPR,linkEvidence,"observed_unverified",version,previousDigest));
    }
    static String hash(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch(java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
