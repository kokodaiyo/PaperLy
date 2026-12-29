package cn.paperly.report.revision;

import cn.paperly.documents.ReportSummaryText.Paragraph;
import org.apache.commons.collections4.sequence.CommandVisitor;
import org.apache.commons.collections4.sequence.SequencesComparator;
import java.util.*;
import java.util.regex.Pattern;

/** Passage identifiers only have meaning inside their submitted version. */
final class ReportComparison {
    record Passage(String id, int version, String section, String paragraph, String text) {}
    record Change(String type, Passage before, Passage after) {}
    record Pair(int baseVersion, int targetVersion, List<Change> changes, UUID basePdf, UUID targetPdf) {}
    record Candidate(Passage before, Passage after, String type) {}
    private record Ranked(Change change, double score) {}
    private record Match(int oldIndex, int newIndex, double score) {}

    private static final Pattern TERM = Pattern.compile("[\\p{IsHan}]|[\\p{IsLatin}\\p{N}]+", Pattern.UNICODE_CHARACTER_CLASS);

    static List<Passage> passages(int version, List<Paragraph> paragraphs, String topic) {
        var rows = new ArrayList<Passage>();
        if (topic != null && !topic.isBlank()) rows.add(new Passage("v"+version+"/topic",version,"课题名称","topic",topic));
        for (var p : paragraphs) rows.add(new Passage("v"+version+"/"+p.id(),version,p.sectionTitle(),p.id(),p.text()));
        if (rows.size()>501 || rows.stream().mapToInt(p->p.text().length()).sum()>32_000)
            throw new IllegalArgumentException("REPORT_TEXT_TOO_LONG");
        return List.copyOf(rows);
    }

    static List<Change> align(List<Passage> old, List<Passage> current) {
        var same = new ArrayList<Change>();
        var removed = new ArrayList<Passage>();
        var added = new ArrayList<Passage>();
        var sections = new LinkedHashSet<String>();
        old.forEach(p->sections.add(p.section()));
        current.forEach(p->sections.add(p.section()));
        for (String section : sections) {
            var left = old.stream().filter(p -> p.section().equals(section)).toList();
            var right = current.stream().filter(p -> p.section().equals(section)).toList();
            var script = new SequencesComparator<>(left.stream().map(Passage::text).toList(),
                    right.stream().map(Passage::text).toList()).getScript();
            script.visit(new CommandVisitor<>() {
                int a, b;
                public void visitKeepCommand(String value) { same.add(new Change("UNCHANGED",left.get(a++),right.get(b++))); }
                public void visitDeleteCommand(String value) { removed.add(left.get(a++)); }
                public void visitInsertCommand(String value) { added.add(right.get(b++)); }
            });
        }

        var oldTerms = removed.stream().map(p->terms(p.text())).toList();
        var newTerms = added.stream().map(p->terms(p.text())).toList();
        var matches = new ArrayList<Match>();
        for (int i=0; i<removed.size(); i++) {
            for (int j=0; j<added.size(); j++) {
                var a=removed.get(i); var b=added.get(j);
                double score=a.text().equals(b.text()) ? 2 : "topic".equals(a.paragraph()) && "topic".equals(b.paragraph()) ? 1 :
                        a.section().equals(b.section()) ? similarity(oldTerms.get(i),newTerms.get(j)) : 0;
                if (score>=0.42) matches.add(new Match(i,j,score));
            }
        }
        matches.sort(Comparator.comparingDouble(Match::score).reversed());
        var usedOld=new boolean[removed.size()]; var usedNew=new boolean[added.size()];
        for (var m:matches) {
            if (usedOld[m.oldIndex()] || usedNew[m.newIndex()]) continue;
            usedOld[m.oldIndex()]=true; usedNew[m.newIndex()]=true;
            same.add(new Change(m.score()==2 ? "MOVED" : "MODIFIED",removed.get(m.oldIndex()),added.get(m.newIndex())));
        }
        for (int i=0;i<removed.size();i++) if (!usedOld[i]) same.add(new Change("DELETED",removed.get(i),null));
        for (int i=0;i<added.size();i++) if (!usedNew[i]) same.add(new Change("ADDED",null,added.get(i)));
        return List.copyOf(same);
    }

    private static Set<String> terms(String text) {
        var result=new HashSet<String>();
        var matcher=TERM.matcher(text.toLowerCase(Locale.ROOT));
        String previous=""; int end=-1;
        while (matcher.find()) {
            String token=matcher.group();
            result.add(token);
            if (end==matcher.start()) result.add(previous+token);
            previous=token; end=matcher.end();
        }
        return result;
    }

    private static double similarity(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        var small=a.size()<b.size()?a:b;
        var other=small==a?b:a;
        int common=0;
        for (String s:small) if (other.contains(s)) common++;
        return common / Math.sqrt((double)a.size()*b.size());
    }

    static List<Candidate> retrieve(String requirement, List<Change> aligned, int limit) {
        var query=terms(requirement);
        var ranked = new ArrayList<Ranked>();
        for (var change:aligned) {
            double score=Math.max(relevance(query,change.before()),relevance(query,change.after()));
            if (score>0) ranked.add(new Ranked(change,score*("UNCHANGED".equals(change.type())?1:1.15)));
        }
        ranked.sort(Comparator.comparingDouble(Ranked::score).reversed());
        var selected = new LinkedHashSet<Change>();
        ranked.stream().limit(limit).forEach(r->selected.add(r.change()));
        // Preserve nearby qualifications, negations and dates even when their vocabulary differs.
        var neighbors=new LinkedHashSet<String>();
        for (var c:selected) { neighbors(c.before(),neighbors); neighbors(c.after(),neighbors); }
        for (var c:aligned) {
            if (selected.size()>=limit+4) break;
            if ((c.before() != null && neighbors.contains(c.before().id())) ||
                    (c.after() != null && neighbors.contains(c.after().id())))
                selected.add(c);
        }
        int chars=0;
        var result=new ArrayList<Candidate>();
        for (var c:selected) {
            int size=(c.before()==null?0:c.before().text().length())+(c.after()==null?0:c.after().text().length());
            if (size+chars>6500) continue;
            chars+=size; result.add(new Candidate(c.before(),c.after(),c.type()));
        }
        return List.copyOf(result);
    }

    private static void neighbors(Passage p, Set<String> ids) {
        if (p==null || !p.paragraph().matches("[0-9]+\\.[0-9]+")) return;
        int dot=p.id().lastIndexOf('.');
        int n=Integer.parseInt(p.id().substring(dot+1));
        ids.add(p.id().substring(0,dot+1)+(n-1));
        ids.add(p.id().substring(0,dot+1)+(n+1));
    }

    private static double relevance(Set<String> query, Passage p) {
        return p==null?0:similarity(query,terms(p.text()))+0.3*similarity(query,terms(p.section()));
    }
}
