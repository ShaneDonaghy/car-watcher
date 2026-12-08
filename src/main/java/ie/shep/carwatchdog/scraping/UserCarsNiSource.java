package ie.shep.carwatchdog.scraping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ie.shep.carwatchdog.config.ScraperProperties;
import ie.shep.carwatchdog.domain.SearchDefinition;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class UserCarsNiSource implements ListingSource {

    private static final Logger log = LoggerFactory.getLogger(UserCarsNiSource.class);
    private static final String NAME = "usercarsni";

    private final ScraperProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private volatile List<JsonNode> makesCache;
    private final Map<String, List<JsonNode>> modelsCache = new ConcurrentHashMap<>();

    public UserCarsNiSource(ScraperProperties properties) {
        this.properties = properties;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String buildSearchUrl(SearchDefinition search, int page) {
        List<String> params = new ArrayList<>();

        String makeId = resolveMakeId(search.getMake());

        addRaw(params, "make", makeId);
        addRaw(params, "model", resolveModelId(makeId, search.getModel()));
        addRaw(params, "keywords", "");
        addRaw(params, "fuel_type", fuelTypeId(search.getFuel()));
        addRaw(params, "trans_type", "0");
        addRaw(params, "age_from", search.getMinYear() != null ? String.valueOf(search.getMinYear()) : "0");
        addRaw(params, "age_to", search.getMaxYear() != null ? String.valueOf(search.getMaxYear()) : "0");
        addRaw(params, "price_from", "0");
        addRaw(params, "price_to", "0");
        addRaw(params, "user_type", "0");
        addRaw(params, "mileage_to", "0");
        addRaw(params, "body_style", "0");

        String engineCc = engineSizeCc(search.getEngineSize());
        if (engineCc != null) {
            addRaw(params, "eng_size[]", engineCc);
        }

        addRaw(params, "homepage_search_attr", "1");
        addRaw(params, "tab_id", "0");
        addRaw(params, "search_type", "1");

        if (page > 1) {
            addRaw(params, "pagepc0", String.valueOf(page));
        }

        String query = String.join("&", params);
        return properties.getUsercarsni().getBaseUrl() + "/search_results.php?" + query;
    }

    @Override
    public SourceResult fetch(SearchDefinition search) {
        var config = properties.getUsercarsni();
        List<CarListing> listings = new ArrayList<>();
        String firstUrl = buildSearchUrl(search, 1);
        Set<String> seenIds = new LinkedHashSet<>();
        int page = 1;
        int maxPages = 50;

        while (page <= maxPages) {
            Document document = get(buildSearchUrl(search, page));
            Elements cards = document.select(config.getListingCardSelector());

            if (cards.isEmpty()) {
                break;
            }

            Set<String> pageIds = new LinkedHashSet<>();
            int newOnPage = 0;

            for (Element card : cards) {
                Element link = card.selectFirst(config.getListingLinkSelector());
                if (link == null) {
                    continue;
                }

                String href = link.absUrl("href");
                if (href.isBlank()) {
                    continue;
                }

                Matcher matcher = Pattern.compile(config.getAdIdRegex()).matcher(href);
                if (!matcher.find()) {
                    continue;
                }

                String externalId = matcher.group(1);
                if (!pageIds.add(externalId) || !seenIds.add(externalId)) {
                    continue;
                }
                newOnPage++;

                String image = null;
                Element img = card.selectFirst(config.getImageSelector());
                if (img != null) {
                    image = firstNonBlank(
                            img.absUrl("src"),
                            img.absUrl("data-src"),
                            img.attr("srcset").isBlank() ? "" : img.attr("srcset").split(" ")[0]
                    );
                }

                // strip the search-query suffix; the path alone identifies the ad
                String cleanUrl = href.split("\\?", 2)[0];

                listings.add(new CarListing(NAME, externalId, cleanUrl, image));
            }

            if (newOnPage == 0) {
                break;
            }

            page++;
            sleep();
        }

        return new SourceResult(NAME, firstUrl, listings, page);
    }

    private String resolveMakeId(String make) {
        if (make == null || make.isBlank()) {
            return "0";
        }

        for (JsonNode node : makes()) {
            if (normalize(node.path("name").asText()).equals(normalize(make))) {
                return node.path("id").asText();
            }
        }

        log.warn("UserCarsNI: unknown make '{}', falling back to make=0", make);
        return "0";
    }

    private String resolveModelId(String makeId, String model) {
        if (model == null || model.isBlank() || "0".equals(makeId)) {
            return "0";
        }

        for (JsonNode node : models(makeId)) {
            if (normalize(node.path("name").asText()).equals(normalize(model))) {
                return node.path("id").asText();
            }
        }

        log.warn("UserCarsNI: unknown model '{}' for make id {}, falling back to model=0", model, makeId);
        return "0";
    }

    private List<JsonNode> makes() {
        List<JsonNode> cached = makesCache;
        if (cached == null) {
            synchronized (this) {
                if (makesCache == null) {
                    makesCache = readJsonArray("/ajax_request.php?v=2&request=indexed_makes:json");
                }
                cached = makesCache;
            }
        }
        return cached;
    }

    private List<JsonNode> models(String makeId) {
        return modelsCache.computeIfAbsent(makeId, id -> {
            try {
                String body = Jsoup.connect(properties.getUsercarsni().getBaseUrl()
                                + "/ajax_request.php?request=models:json")
                        .userAgent(properties.getUserAgent())
                        .data("make", id)
                        .ignoreContentType(true)
                        .timeout(20_000)
                        .post()
                        .body()
                        .text();
                List<JsonNode> nodes = new ArrayList<>();
                for (JsonNode node : objectMapper.readTree(body)) {
                    nodes.add(node);
                }
                return nodes;
            } catch (IOException e) {
                log.warn("UserCarsNI: unable to load models for make id {}: {}", id, e.getMessage());
                return List.of();
            }
        });
    }

    private List<JsonNode> readJsonArray(String path) {
        try {
            String body = Jsoup.connect(properties.getUsercarsni().getBaseUrl() + path)
                    .userAgent(properties.getUserAgent())
                    .ignoreContentType(true)
                    .timeout(20_000)
                    .get()
                    .body()
                    .text();
            List<JsonNode> nodes = new ArrayList<>();
            for (JsonNode node : objectMapper.readTree(body)) {
                nodes.add(node);
            }
            return nodes;
        } catch (IOException e) {
            throw new IllegalStateException("Unable to load UserCarsNI lookup data: " + path, e);
        }
    }

    private String normalize(String value) {
        return value == null ? "" : value.toLowerCase()
                .replace('-', ' ')
                .replace('_', ' ')
                .trim()
                .replaceAll("\\s+", " ");
    }

    private String fuelTypeId(String fuel) {
        if (fuel == null || fuel.isBlank()) {
            return "0";
        }
        String normalized = fuel.toLowerCase();
        if (normalized.contains("diesel")) {
            return "2";
        }
        if (normalized.contains("petrol") || normalized.contains("gasoline")) {
            return "1";
        }
        if (normalized.contains("electric")) {
            return "13";
        }
        if (normalized.contains("hybrid")) {
            return "6270282";
        }
        if (normalized.contains("other")) {
            return "3";
        }
        return "0";
    }

    private String engineSizeCc(String engineSize) {
        if (engineSize == null || engineSize.isBlank()) {
            return null;
        }
        try {
            double value = Double.parseDouble(engineSize.trim());
            long cc = value <= 100 ? Math.round(value * 1000) : Math.round(value);
            return String.valueOf(cc);
        } catch (NumberFormatException e) {
            log.warn("UserCarsNI: unparseable engine size '{}', skipping eng_size filter", engineSize);
            return null;
        }
    }

    private Document get(String url) {
        try {
            return Jsoup.connect(url)
                    .userAgent(properties.getUserAgent())
                    .referrer(properties.getUsercarsni().getBaseUrl())
                    .timeout(20_000)
                    .get();
        } catch (IOException e) {
            throw new IllegalStateException("Unable to fetch UserCarsNI page: " + url, e);
        }
    }

    private void addRaw(List<String> params, String key, String value) {
        params.add(URLEncoder.encode(key, StandardCharsets.UTF_8)
                + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private void sleep() {
        try {
            Thread.sleep(properties.getRequestDelayMs());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
