package com.aiassistant.cli;

import com.fasterxml.jackson.databind.JsonNode;

/** Local, script-free view. Only numeric identifiers and escaped text come from the server. */
final class PlanDiagram {
    private PlanDiagram() {}

    static String render(JsonNode files) {
        var graph = files.path("graph");
        var html = new StringBuilder("""
                <!doctype html>
                <html lang="ru"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
                <title>Шаги и критерии приёмки</title>
                <style>
                *{box-sizing:border-box}body{margin:0;color:#173040;background:#f3f6f7;font:17px/1.5 system-ui,sans-serif}
                main,header>div{max-width:1080px;padding:24px;margin:auto;overflow-wrap:anywhere}
                header{background:#123040;color:white;border-bottom:5px solid #6bd4b0}
                h1{font-size:clamp(23px,3vw,34px);line-height:1.2;margin:8px 0}
                small{color:#8fe8c6;letter-spacing:1px}nav{display:flex;flex-wrap:wrap;gap:10px;margin:18px 0}
                a,summary{font-weight:600;color:#07695e;cursor:pointer}
                a{background:#dcf4ed;border-radius:8px;padding:5px 13px;text-decoration:none}
                a:hover,summary:hover{text-decoration:underline}
                details{border:1px solid #ccdadd;border-radius:10px;background:white;padding:14px;margin:8px 0}
                section{position:relative;display:grid;grid-template-columns:1fr 1fr;gap:28px;padding:0 0 20px 46px}
                section:before{content:"";position:absolute;left:16px;top:0;bottom:0;border-left:2px solid #74b3a8}
                section:last-child:before{bottom:auto}
                b{position:absolute;left:0;top:0;border-radius:50%;width:34px;text-align:center;line-height:34px;
                  background:#12675e;color:white}
                article{padding:14px 18px;background:white;border-left:4px solid #428d87;border-radius:6px;align-self:start}
                aside details{margin-top:0;border-left:3px dashed #598095}
                aside details:target{outline:3px solid #c78629;scroll-margin-top:16px}
                .note{white-space:pre-line}p{margin:8px 0}strong{color:#245475}
                @media(max-width:720px){section{display:block}main,header>div{padding:16px}aside details{margin-top:8px}}
                @media print{body{font-size:10pt;background:white}section,details{break-inside:avoid}nav{display:none}}
                </style></head><body><header><div><small>ПЛАН РАЗРАБОТКИ · ШАГИ И ПРИЁМКА</small><h1>
                """);
        html.append(text(graph.path("title"))).append("</h1>Коммит ").append(text(graph.path("base")))
                .append("</div></header><main>");
        for (String field : new String[]{"review", "estimate"}) {
            html.append("<details><summary>").append(field.equals("review") ? "Независимое ревью" : "Оценка разработки")
                    .append("</summary><p class=\"note\">").append(text(files.path(field))).append("</p></details>");
        }
        html.append("<p>Нажми на номер критерия, чтобы перейти к проверке. Раскрой её для просмотра ожидаемого результата.</p><nav>");
        for (var check : graph.path("checks")) {
            int n = check.path("number").asInt();
            html.append("<a href=\"#k").append(n).append("\">К").append(n).append("</a>");
        }
        html.append("</nav>");
        int step = 0;
        for (var work : graph.path("steps")) {
            html.append("<section><b>").append(++step).append("</b><article>").append(text(work)).append("</article><aside>");
            for (var check : graph.path("checks")) {
                if (check.path("step").asInt() != step) continue;
                int n = check.path("number").asInt();
                html.append("<details id=\"k").append(n).append("\"><summary>К").append(n).append(" · ")
                        .append(text(check.path("criterion"))).append("</summary><p><strong>Проверка</strong> · ")
                        .append(text(check.path("test"))).append("</p><p><strong>Ожидание</strong> · ")
                        .append(text(check.path("expected"))).append("</p></details>");
            }
            html.append("</aside></section>");
        }
        return html.append("</main></body></html>").toString();
    }

    private static String text(JsonNode node) {
        return node.asText("").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
