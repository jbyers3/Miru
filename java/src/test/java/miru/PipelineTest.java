package miru;

import java.util.*;
import static miru.Pipeline.*;

public class PipelineTest {
    public static void main(String[] args) {
        var saved = new ArrayList<Signal>();
        var readers = new ArrayList<Collector>();
        readers.add(new Collector("bad", () -> { throw new Exception("private"); }));
        readers.addAll(demo());
        var result = run(readers, saved::addAll);
        if (!result.failed() || result.statuses().toString().contains("private")
                || saved.size() != 13 || !saved.equals(result.signals()))
            throw new AssertionError("Failure isolation or redaction");
        if (!run(demo(), batch -> { throw new Exception(); }).signals().isEmpty())
            throw new AssertionError("Failed writes should not be published");
        for (var s : saved)
            System.out.println(String.join("\t",s.source(),s.application(),s.resource(),
                    s.metric(),s.value().toString(),s.unit(),s.status()));
    }
}
