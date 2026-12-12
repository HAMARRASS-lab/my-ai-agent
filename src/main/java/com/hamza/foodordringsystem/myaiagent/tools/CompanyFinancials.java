package com.hamza.foodordringsystem.myaiagent.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

// Real financial numbers for a company: live market data from Yahoo Finance and the
// latest reported figures (revenue, profit, ...) from Wikidata. Both sources are free and keyless.
@Service("companyFinancials")
public class CompanyFinancials implements Function<CompanyFinancials.Request, CompanyFinancials.Response> {

    private static final Logger log = LoggerFactory.getLogger(CompanyFinancials.class);

    // Same business-only search as CountryIdentityInfo, but only returns the best matching item.
    private static final String SEARCH_QUERY = """
            SELECT ?item ?itemLabel WHERE {
              SERVICE wikibase:mwapi {
                bd:serviceParam wikibase:api "EntitySearch"; wikibase:endpoint "www.wikidata.org";
                                mwapi:search "%s"; mwapi:language "en".
                ?item wikibase:apiOutputItem mwapi:item. ?num wikibase:apiOrdinal true.
              }
              ?item wdt:P31/wdt:P279* wd:Q4830453.
              SERVICE wikibase:label { bd:serviceParam wikibase:language "en". }
            } ORDER BY ?num LIMIT 1
            """;

    // Looked up separately from the search: combining both in one query is far too slow on Wikidata.
    private static final String FIGURES_QUERY = """
            SELECT ?prop ?amount ?currency ?date ?rank WHERE {
              VALUES ?item { wd:%s }
              VALUES (?p ?ps ?psv ?prop) {
                (p:P2139 ps:P2139 psv:P2139 "Revenue")
                (p:P3362 ps:P3362 psv:P3362 "Operating income")
                (p:P2295 ps:P2295 psv:P2295 "Net profit")
                (p:P2226 ps:P2226 psv:P2226 "Market capitalization")
                (p:P1128 ps:P1128 psv:P1128 "Employees")
              }
              ?item ?p ?st . ?st ?ps ?amount ; wikibase:rank ?rank .
              FILTER(?rank != wikibase:DeprecatedRank)
              OPTIONAL { ?st ?psv ?v . ?v wikibase:quantityUnit ?unit . ?unit wdt:P498 ?currency . }
              OPTIONAL { ?st pq:P585 ?date }
            }
            """;

    private static final List<String> FIGURE_ORDER =
            List.of("Revenue", "Operating income", "Net profit", "Market capitalization", "Employees");
    private static final String PREFERRED_RANK = "http://wikiba.se/ontology#PreferredRank";
    // How many fiscal years of history to keep per figure.
    static final int HISTORY_YEARS = 5;

    private final RestClient wikidata;
    private final RestClient yahoo;

    public CompanyFinancials(RestClient.Builder builder) {
        this.wikidata = builder.clone()
                .baseUrl("https://query.wikidata.org/sparql")
                .defaultHeader("User-Agent", "my-ai-agent/0.1 (https://github.com/HAMARRASS-lab/my-ai-agent)")
                .build();
        // Yahoo rejects requests without a browser-like User-Agent.
        this.yahoo = builder.clone()
                .baseUrl("https://query1.finance.yahoo.com")
                .defaultHeader("User-Agent", "Mozilla/5.0")
                .build();
    }

    public record Request(String companyName) {
    }

    public record Response(String companyName, boolean found, StockQuote stock, List<Figure> reportedFigures,
                           List<Series> evolution) {
    }

    public record StockQuote(String ticker, String companyName, String exchange, String currency, Double price,
                             Double dayChangePercent, Double oneYearChangePercent,
                             Double fiftyTwoWeekLow, Double fiftyTwoWeekHigh, String asOf) {
    }

    // Year-by-year values of one figure, oldest first. Only series with at least two years are returned.
    public record Series(String name, List<YearValue> points) {
    }

    // changePercent is the growth over the previous point, null when there is none or the currencies differ.
    public record YearValue(int year, double value, String currency, Double changePercent) {
    }

    // currency is null for counts such as Employees; year is the fiscal year the figure refers to.
    public record Figure(String name, double value, String currency, Integer year) {
    }

    @Override
    public Response apply(Request request) {
        String name = request.companyName() == null ? "" : request.companyName().trim();
        StockQuote stock = fetchQuote(name);
        List<Map<String, Value>> rows = fetchFigureRows(name);
        List<Figure> figures = latestPerFigure(rows);
        return new Response(name, stock != null || !figures.isEmpty(), stock, figures, evolution(rows));
    }

    // --- Yahoo Finance ---

    @JsonIgnoreProperties(ignoreUnknown = true)
    record YahooSearch(List<YahooSearchQuote> quotes) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record YahooSearchQuote(String symbol, String quoteType, String longname, String shortname, String exchDisp) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record YahooChart(Chart chart) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        record Chart(List<Result> result) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record Result(Meta meta, Indicators indicators) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record Indicators(List<Quote> quote) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record Quote(List<Double> close) {
        }

        @JsonIgnoreProperties(ignoreUnknown = true)
        record Meta(String currency, Double regularMarketPrice, Double chartPreviousClose,
                    Double regularMarketChangePercent, Double fiftyTwoWeekLow, Double fiftyTwoWeekHigh,
                    Long regularMarketTime) {
        }
    }

    StockQuote fetchQuote(String name) {
        try {
            YahooSearch search = yahoo.get()
                    .uri(uri -> uri.path("/v1/finance/search")
                            .queryParam("q", name).queryParam("quotesCount", 5).queryParam("newsCount", 0).build())
                    .retrieve()
                    .body(YahooSearch.class);
            // The first equity is normally the company's primary listing (e.g. RNO.PA for Renault).
            YahooSearchQuote match = search == null || search.quotes() == null ? null : search.quotes().stream()
                    .filter(q -> "EQUITY".equals(q.quoteType()))
                    .findFirst()
                    .orElse(null);
            if (match == null) {
                return null;
            }

            YahooChart chart = yahoo.get()
                    .uri(uri -> uri.path("/v8/finance/chart/{symbol}")
                            .queryParam("range", "1d").queryParam("interval", "1d").build(match.symbol()))
                    .retrieve()
                    .body(YahooChart.class);
            YahooChart.Meta meta = chart == null || chart.chart() == null || chart.chart().result() == null
                    || chart.chart().result().isEmpty() ? null : chart.chart().result().get(0).meta();
            if (meta == null || meta.regularMarketPrice() == null) {
                return null;
            }

            Double change = meta.regularMarketChangePercent();
            if (change == null) {
                change = percentChange(meta.chartPreviousClose(), meta.regularMarketPrice());
            }
            return new StockQuote(
                    match.symbol(),
                    match.longname() != null ? match.longname() : match.shortname(),
                    match.exchDisp(),
                    meta.currency(),
                    meta.regularMarketPrice(),
                    round2(change),
                    round2(percentChange(fetchYearAgoClose(match.symbol()), meta.regularMarketPrice())),
                    meta.fiftyTwoWeekLow(),
                    meta.fiftyTwoWeekHigh(),
                    meta.regularMarketTime() == null ? null : Instant.ofEpochSecond(meta.regularMarketTime()).toString());
        } catch (Exception e) {
            log.warn("Yahoo Finance lookup failed for '{}': {}", name, e.getMessage());
            return null;
        }
    }

    // The first close of a one-year range is the price about a year ago. Missing history only drops the 1y change.
    Double fetchYearAgoClose(String symbol) {
        try {
            YahooChart chart = yahoo.get()
                    .uri(uri -> uri.path("/v8/finance/chart/{symbol}")
                            .queryParam("range", "1y").queryParam("interval", "1mo").build(symbol))
                    .retrieve()
                    .body(YahooChart.class);
            if (chart == null || chart.chart() == null || chart.chart().result() == null || chart.chart().result().isEmpty()) {
                return null;
            }
            YahooChart.Indicators indicators = chart.chart().result().get(0).indicators();
            if (indicators == null || indicators.quote() == null || indicators.quote().isEmpty()
                    || indicators.quote().get(0).close() == null) {
                return null;
            }
            return indicators.quote().get(0).close().stream().filter(c -> c != null).findFirst().orElse(null);
        } catch (Exception e) {
            log.warn("Yahoo Finance history lookup failed for '{}': {}", symbol, e.getMessage());
            return null;
        }
    }

    static Double percentChange(Double from, Double to) {
        return from == null || to == null || from == 0 ? null : (to - from) / Math.abs(from) * 100;
    }

    private static Double round2(Double value) {
        return value == null ? null : Math.round(value * 100) / 100.0;
    }

    // --- Wikidata ---

    @JsonIgnoreProperties(ignoreUnknown = true)
    record SparqlResult(Results results) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Results(List<Map<String, Value>> bindings) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Value(String value) {
    }

    List<Map<String, Value>> fetchFigureRows(String name) {
        try {
            List<Map<String, Value>> match = sparql(SEARCH_QUERY.formatted(name.replace("\\", "").replace("\"", "")));
            if (match.isEmpty()) {
                return List.of();
            }
            String itemUri = text(match.get(0), "item");
            String qid = itemUri.substring(itemUri.lastIndexOf('/') + 1);
            return sparql(FIGURES_QUERY.formatted(qid));
        } catch (Exception e) {
            log.warn("Wikidata financials lookup failed for '{}': {}", name, e.getMessage());
            return List.of();
        }
    }

    // Newest date first; within the same date a preferred-rank statement wins.
    private static final Comparator<Map<String, Value>> NEWEST_FIRST = Comparator
            .comparing((Map<String, Value> row) -> {
                String date = text(row, "date");
                return date == null ? "" : date;
            })
            .thenComparing(row -> PREFERRED_RANK.equals(text(row, "rank")))
            .reversed();

    // Wikidata keeps one statement per year; keep the most recent one (preferred rank wins a tie).
    static List<Figure> latestPerFigure(List<Map<String, Value>> rows) {
        Map<String, Map<String, Value>> latest = new LinkedHashMap<>();
        rows.stream()
                .sorted(NEWEST_FIRST)
                .forEach(row -> latest.putIfAbsent(text(row, "prop"), row));

        List<Figure> figures = new ArrayList<>();
        for (String figure : FIGURE_ORDER) {
            Map<String, Value> row = latest.get(figure);
            if (row == null) {
                continue;
            }
            String date = text(row, "date");
            figures.add(new Figure(
                    figure,
                    Double.parseDouble(text(row, "amount")),
                    text(row, "currency"),
                    year(date)));
        }
        return figures;
    }

    // One value per fiscal year for each figure (the last HISTORY_YEARS years), with year-over-year growth.
    static List<Series> evolution(List<Map<String, Value>> rows) {
        Map<String, Map<Integer, Map<String, Value>>> byFigure = new LinkedHashMap<>();
        rows.stream()
                .sorted(NEWEST_FIRST)
                .filter(row -> year(text(row, "date")) != null)
                .forEach(row -> byFigure.computeIfAbsent(text(row, "prop"), k -> new java.util.TreeMap<>())
                        .putIfAbsent(year(text(row, "date")), row));

        List<Series> series = new ArrayList<>();
        for (String figure : FIGURE_ORDER) {
            Map<Integer, Map<String, Value>> years = byFigure.get(figure);
            if (years == null || years.size() < 2) {
                continue;
            }
            List<YearValue> points = new ArrayList<>();
            YearValue previous = null;
            for (Map.Entry<Integer, Map<String, Value>> entry : years.entrySet()) {
                double value = Double.parseDouble(text(entry.getValue(), "amount"));
                String currency = text(entry.getValue(), "currency");
                Double change = previous != null && java.util.Objects.equals(previous.currency(), currency)
                        ? round2(percentChange(previous.value(), value)) : null;
                previous = new YearValue(entry.getKey(), value, currency, change);
                points.add(previous);
            }
            List<YearValue> recent = points.subList(Math.max(0, points.size() - HISTORY_YEARS), points.size());
            series.add(new Series(figure, List.copyOf(recent)));
        }
        return series;
    }

    // "2024-01-01T00:00:00Z" -> 2024
    private static Integer year(String date) {
        return date == null ? null : Integer.valueOf(date.substring(0, date.indexOf('-', 1)));
    }

    private List<Map<String, Value>> sparql(String query) {
        SparqlResult result = wikidata.get()
                .uri(uri -> uri.queryParam("query", "{query}").build(query))
                .accept(MediaType.valueOf("application/sparql-results+json"))
                .retrieve()
                .body(SparqlResult.class);
        return result == null || result.results() == null ? List.of() : result.results().bindings();
    }

    private static String text(Map<String, Value> row, String key) {
        Value value = row.get(key);
        return value == null ? null : value.value();
    }
}
