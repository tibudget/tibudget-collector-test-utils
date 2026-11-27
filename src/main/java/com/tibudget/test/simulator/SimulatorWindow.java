package com.tibudget.test.simulator;

import com.tibudget.test.diagnostics.DiagnosticRedactor;
import com.tibudget.test.runner.CollectorInputs;
import com.tibudget.test.runner.EncryptedInputStore;
import com.tibudget.test.runner.CollectState;
import com.tibudget.api.CollectorPlugin;
import com.tibudget.test.javascript.JavaScriptCollector;
import com.tibudget.test.javascript.JavaScriptCollectorPackage;
import com.tibudget.api.CounterpartyProvider;
import com.tibudget.api.OTPProvider;
import com.tibudget.api.exceptions.MessagesException;
import com.tibudget.dto.*;
import com.tibudget.test.CookieJarPersistent;
import com.tibudget.test.InternetProviderOkHttp;
import com.tibudget.test.PDFToolsProviderPDFBox;
import javafx.animation.*;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.*;
import javafx.collections.transformation.FilteredList;
import javafx.collections.transformation.SortedList;
import javafx.geometry.*;
import javafx.scene.*;
import javafx.scene.control.*;
import javafx.scene.image.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.stage.*;
import javafx.util.Duration;
import javafx.scene.web.WebView;
import okhttp3.OkHttpClient;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.*;

/**
 * Desktop workspace for any registered CollectorPlugin, with local state and diagnostic inspectors.
 * Collectors and network requests run off the JavaFX thread; result lists are read only after collect returns.
 */
public final class SimulatorWindow extends Application {
    private static final int MAX_REQUESTS = 1000;
    private static final int MAX_LOG_CHARACTERS = 200_000;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());
    private final SimulatorMessages text = SimulatorMessages.system();
    private final DiagnosticRedactor redactor = new DiagnosticRedactor();
    private final Queue<String> logQueue = new ConcurrentLinkedQueue<>();
    private final Queue<InterceptorNetworkInspector.Exchange> networkQueue = new ConcurrentLinkedQueue<>();
    private final ObservableList<InterceptorNetworkInspector.Exchange> exchanges = FXCollections.observableArrayList();
    private final TreeItem<FinancialRow> recurringRoot = new TreeItem<>();
    private final TreeItem<FinancialRow> accountRoot = new TreeItem<>();
    private final TreeTableView<FinancialRow> accountTable = new TreeTableView<>(accountRoot);
    private final TreeTableView<FinancialRow> recurringTable = new TreeTableView<>(recurringRoot);
    private final TableView<InterceptorNetworkInspector.Exchange> networkTable = new TableView<>();
    private final TextArea logs = textArea(text.get("logs.placeholder"));
    private final TextArea objectDetails = textArea(text.get("object.placeholder"));
    private final ListView<FileDto> attachments = new ListView<>();
    private final Label status = new Label(text.get("status.configure"));
    private final Label progressLabel = new Label("0%");
    private final Label elapsed = new Label("00:00");
    private final Label accountCount = new Label("0");
    private final Label transactionCount = new Label("0");
    private final Label recurringCount = new Label("0");
    private final Label requestCount = new Label("0");
    private final ProgressBar progress = new ProgressBar(0);
    private final Button run = new Button(text.get("button.collect"));
    private final Circle recordIcon = new Circle(5, Color.web("#df3348"));
    private final Button record = new Button(text.get("button.record"), recordIcon);
    private final Hyperlink scenarioLink = new Hyperlink();
    private FadeTransition recordingAnimation;
    private EncryptedInputStore savedSettings;
    private final Button scratch = new Button(text.get("button.fresh"));
    private final Button stopButton = new Button(text.get("button.stop"));
    private final Button aboutButton = new Button(text.get("button.about"));
    private final Button settingsButton = new Button(text.get("button.settings"));
    private final CheckBox followLogs = new CheckBox(text.get("button.follow"));
    private final Map<String, String> counterparties = new HashMap<>();
    private Map<String, Object> inputValues = new LinkedHashMap<>();
    private Supplier<CollectorPlugin> factory;
    private CollectorInputs inputs;
    private CollectorInputsDialog inputDialog;
    private ResourceBundle messages;
    private Stage window;
    private Path directory;
    private volatile CollectorPlugin activeCollector;
    private volatile Thread worker;
    private volatile boolean stopRequested;
    private boolean configured;
    private boolean closing;
    private boolean openId;
    private long started;
    private int previousProgress = -1;
    private long requestTotal;
    private Timeline pulse;
    private Dialog<?> activePrompt;
    private Handler logHandler;
    private Handler[] originalHandlers;
    private Level originalLevel;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private Thread shutdownHook;

    @Override
    public void start(Stage stage) {
        window = stage;
        stage.setTitle(text.get("window.title"));
        try {
            stage.getIcons().add(new Image(Objects.requireNonNull(getClass().getResource("application-icon.png")).toExternalForm()));
            startupLog("INFO", "Starting simulator: Java " + System.getProperty("java.version") + ", JavaFX " + System.getProperty("javafx.runtime.version"));
            startupLog("INFO", "Simulator classes loaded from " + getClass().getProtectionDomain().getCodeSource().getLocation());
            startupLog("INFO", "Discovering CollectorPlugin providers.");
            List<String> arguments = getParameters().getRaw();
            if (!arguments.isEmpty()) {
                if (arguments.size() != 2 || !arguments.getFirst().equals("--plugin-dir")) {
                    throw new IllegalArgumentException("Usage: TibuSimulator [--plugin-dir directory]");
                }
                JavaScriptCollectorPackage plugin = new JavaScriptCollectorPackage(Path.of(arguments.get(1)));
                factory = plugin::createCollector;
            } else {
                List<ServiceLoader.Provider<CollectorPlugin>> providers = ServiceLoader.load(CollectorPlugin.class).stream().toList();
                startupLog("INFO", "CollectorPlugin providers found: " + providers.size());
                if (providers.size() != 1) throw new IllegalStateException("Expected exactly one CollectorPlugin in META-INF/services; found " + providers.size());
                factory = providers.getFirst()::get;
            }
            CollectorPlugin collector = factory.get();
            try {
                messages = collector instanceof JavaScriptCollector javascript ? javascript.plugin().messages(Locale.getDefault(Locale.Category.DISPLAY))
                        : ResourceBundle.getBundle("messages", Locale.getDefault(Locale.Category.DISPLAY), collector.getClass().getClassLoader());
            } catch (MissingResourceException ignored) {
                startupLog("WARN", "No collector messages bundle for locale " + Locale.getDefault());
                // A collector without translations can still be inspected using its class name and input names.
            }
            String collectorIdentity = collector instanceof JavaScriptCollector javascript ? javascript.plugin().identity() : collector.getClass().getName();
            directory = Path.of("target", "com/tibudget/test", collectorIdentity);
            startupLog("INFO", "Reading collector inputs.");
            inputs = new CollectorInputs(factory, messages);
            inputDialog = new CollectorInputsDialog(inputs, messages, text);
            try {
                savedSettings = new EncryptedInputStore(Path.of(System.getProperty("user.home"), ".config", "tibudget", "simulator"), collectorIdentity);
                var saved = savedSettings.load();
                if (!saved.isEmpty()) {
                    inputValues = inputs.restore(saved, redactor);
                    inputs.protect(inputValues, redactor);
                    configured = true;
                    startupLog("INFO", "Encrypted collector inputs restored.");
                }
            } catch (Exception failure) {
                startupLog("WARN", "Saved inputs could not be restored; open Settings to enter them again (" + failure.getClass().getSimpleName() + ").");
            }
            openId = collector.getOpenIdJSONConfiguration() != null;
            installLogging();
            startupLog("INFO", "Building simulator window; OpenID configured: " + openId);
            BorderPane root = new BorderPane();
            root.getStyleClass().add("workspace");
            root.setTop(header(collector));
            SplitPane results = resultWorkspace();
            SplitPane diagnostics = new SplitPane(networkPanel(), logPanel());
            diagnostics.setDividerPositions(.54);
            SplitPane workspace = new SplitPane(results, diagnostics);
            workspace.setOrientation(Orientation.VERTICAL);
            workspace.setDividerPositions(.56);
            ScrollPane workspaceScroll = new ScrollPane(workspace);
            workspaceScroll.setFitToWidth(true);
            workspaceScroll.setFitToHeight(true);
            root.setCenter(workspaceScroll);
            scenarioLink.setId("scenarioLink");
            scenarioLink.setVisible(false);
            scenarioLink.setManaged(false);
            recordingAnimation = new FadeTransition(Duration.millis(550), recordIcon);
            recordingAnimation.setFromValue(1);
            recordingAnimation.setToValue(.15);
            recordingAnimation.setAutoReverse(true);
            recordingAnimation.setCycleCount(Animation.INDEFINITE);
            Scene scene = new Scene(root, 1440, 960);
            var stylesheet = Objects.requireNonNull(getClass().getResource("simulator.css"), "Missing simulator stylesheet: /com/tibudget/test/simulator/simulator.css");
            startupLog("INFO", "Loading simulator stylesheet: " + stylesheet);
            scene.getStylesheets().add(stylesheet.toExternalForm());
            scene.widthProperty().addListener((observable, oldValue, width) -> {
                boolean narrow = width.doubleValue() < 1080;
                Orientation orientation = narrow ? Orientation.VERTICAL : Orientation.HORIZONTAL;
                workspaceScroll.setFitToHeight(!narrow);
                workspace.setMinHeight(narrow ? 1320 : 280);
                workspace.setPrefHeight(narrow ? 1420 : Region.USE_COMPUTED_SIZE);
                if (diagnostics.getOrientation() != orientation) {
                    diagnostics.setOrientation(orientation);
                    results.setOrientation(orientation);
                    diagnostics.setDividerPositions(.5);
                    results.setDividerPositions(narrow ? .62 : .72);
                }
            });
            stage.setScene(scene);
            stage.setMinWidth(820);
            stage.setMinHeight(700);
            stage.setOnCloseRequest(event -> {
                if (isRunning()) {
                    event.consume();
                    closing = true;
                    requestStop();
                }
            });
            run.setOnAction(event -> startRun(false, false));
            record.setOnAction(event -> startRun(false, true));
            scratch.setOnAction(event -> startRun(true, false));
            stopButton.setOnAction(event -> requestStop());
            settingsButton.setOnAction(event -> showSettings());
            aboutButton.setOnAction(event -> showAbout());
            setBusy(false);
            if (configured) setStatus(text.get("status.ready"), "ready");
            if (openId) setStatus(text.get("status.openid"), "warning");
            pulse = new Timeline(new KeyFrame(Duration.millis(200), event -> refreshDiagnostics()));
            pulse.setCycleCount(Animation.INDEFINITE);
            pulse.play();
            shutdownHook = new Thread(() -> {
                stopRequested = true;
                CollectorPlugin current = activeCollector;
                if (current != null) {
                    try {
                        current.stop();
                    } catch (RuntimeException failure) {
                        appendLog("ERROR", "stop() failed during shutdown: " + failure.getClass().getSimpleName());
                    }
                }
                Platform.runLater(() -> {
                    if (activePrompt != null) activePrompt.close();
                });
                Thread currentWorker = worker;
                if (currentWorker != null) {
                    try {
                        currentWorker.join(30_000);
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                    }
                }
            }, "simulator-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdownHook);
            startupLog("INFO", "Showing simulator window.");
            stage.show();
            startupLog("INFO", "Simulator ready. Configure inputs in Settings, then start a collect.");
        } catch (Exception | LinkageError | ServiceConfigurationError failure) {
            startupLog("ERROR", "Simulator startup failed:\n" + stackTrace(failure));
            Alert alert = new Alert(Alert.AlertType.ERROR, text.get("error.start.message", failure.getClass().getSimpleName()), ButtonType.CLOSE);
            alert.setTitle(text.get("error.start.title"));
            localizeButtons(alert);
            alert.showAndWait();
            Platform.exit();
        }
    }

    private Node header(CollectorPlugin collector) {
        Label name = new Label(message("title", collector.getClass().getSimpleName()));
        name.getStyleClass().add("collector-title");
        Label description = new Label(message("description.long", message("description", text.get("collector.description"))));
        description.setWrapText(true);
        description.getStyleClass().add("description");
        Label implementation = new Label(collector.getClass().getName());
        implementation.getStyleClass().add("implementation");
        VBox identity = new VBox(3, name, description, implementation);
        HBox.setHgrow(identity, Priority.ALWAYS);
        StackPane logo = new StackPane(new Label("T"));
        logo.getStyleClass().add("logo");
        try (InputStream stream = collector instanceof JavaScriptCollector javascript ? Files.newInputStream(javascript.plugin().resource("logo.png"))
                : collector.getClass().getClassLoader().getResourceAsStream("logo.png")) {
            if (stream != null) {
                ImageView image = new ImageView(new Image(stream));
                image.setFitWidth(72);
                image.setFitHeight(72);
                image.setPreserveRatio(true);
                image.setSmooth(true);
                logo.getChildren().setAll(image);
            }
        } catch (IOException failure) {
            appendLog("WARN", "Collector logo could not be loaded.");
        }
        HBox identityRow = new HBox(12, logo, identity);
        identityRow.setAlignment(Pos.CENTER_LEFT);
        run.setId("runButton");
        record.setId("recordButton");
        scratch.setId("scratchButton");
        stopButton.setId("stopButton");
        settingsButton.setId("settingsButton");
        aboutButton.setId("aboutButton");
        run.getStyleClass().add("primary");
        stopButton.getStyleClass().add("danger");
        FlowPane actions = new FlowPane(8, 6, run, record, scratch, stopButton, settingsButton, aboutButton);
        actions.setAlignment(Pos.CENTER_RIGHT);
        HBox.setHgrow(actions, Priority.ALWAYS);
        status.getStyleClass().add("status");
        HBox controls = new HBox(16, status, spacer(), actions);
        controls.setAlignment(Pos.CENTER_LEFT);
        progress.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(progress, Priority.ALWAYS);
        progressLabel.setMinWidth(45);
        progressLabel.getStyleClass().add("progress-label");
        elapsed.getStyleClass().add("muted");
        HBox progressRow = new HBox(12, progress, progressLabel, elapsed);
        progressRow.setAlignment(Pos.CENTER_LEFT);
        HBox metrics = new HBox(12, metric(text.get("metric.accounts"), accountCount), metric(text.get("metric.transactions"), transactionCount), metric(text.get("metric.recurring"), recurringCount), metric(text.get("metric.requests"), requestCount));
        for (Node child : metrics.getChildren()) HBox.setHgrow(child, Priority.ALWAYS);
        VBox heading = new VBox(8, identityRow, controls, scenarioLink, progressRow, metrics);
        heading.getStyleClass().add("heading");
        return heading;
    }

    private Node metric(String text, Label value) {
        Label label = new Label(text);
        label.getStyleClass().add("metric-label");
        value.getStyleClass().add("metric-value");
        HBox box = new HBox(10, value, label);
        box.setAlignment(Pos.CENTER_LEFT);
        box.getStyleClass().add("metric");
        return box;
    }

    private SplitPane resultWorkspace() {
        accountTable.setId("accountTable");
        accountTable.setShowRoot(false);
        accountTable.setColumnResizePolicy(TreeTableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        accountTable.setPlaceholder(new Label(text.get("accounts.placeholder")));
        treeColumn(accountTable, text.get("column.account"), 270, row -> row.label());
        treeColumn(accountTable, text.get("column.id"), 160, row -> row.id());
        treeColumn(accountTable, text.get("column.type"), 110, row -> row.type());
        treeColumn(accountTable, text.get("column.date"), 150, row -> row.date());
        treeColumn(accountTable, text.get("column.state"), 100, row -> row.state());
        treeColumn(accountTable, text.get("column.balance"), 145, row -> row.amount());
        treeColumn(accountTable, text.get("column.files"), 60, row -> row.files());
        accountTable.getSelectionModel().selectedItemProperty().addListener((observable, oldValue, selected) -> {
            if (selected != null && selected.getValue() != null) showObject(selected.getValue().value);
        });
        recurringTable.setId("recurringTable");
        recurringTable.setShowRoot(false);
        recurringTable.setColumnResizePolicy(TreeTableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        recurringTable.setPlaceholder(new Label(text.get("recurring.placeholder")));
        treeColumn(recurringTable, text.get("column.recurring"), 270, FinancialRow::label);
        treeColumn(recurringTable, text.get("column.id"), 150, FinancialRow::id);
        treeColumn(recurringTable, text.get("column.accountUuid"), 160, FinancialRow::accountUuid);
        treeColumn(recurringTable, text.get("column.amount"), 130, FinancialRow::amount);
        treeColumn(recurringTable, text.get("column.every"), 110, FinancialRow::recurrence);
        treeColumn(recurringTable, text.get("column.state"), 100, FinancialRow::state);
        treeColumn(recurringTable, text.get("column.start"), 150, FinancialRow::date);
        treeColumn(recurringTable, text.get("column.end"), 150, FinancialRow::endDate);
        treeColumn(recurringTable, text.get("column.files"), 60, FinancialRow::files);
        recurringTable.getSelectionModel().selectedItemProperty().addListener((observable, oldValue, selected) -> {
            if (selected != null && selected.getValue() != null) showObject(selected.getValue().value);
        });
        TabPane resultTabs = tabs(tab(text.get("tab.accounts"), accountTable), tab(text.get("tab.recurring"), recurringTable));
        resultTabs.setId("resultTabs");
        VBox resultPanel = panel(text.get("panel.results"), text.get("panel.results.help"), resultTabs);
        attachments.setPrefHeight(90);
        attachments.setPlaceholder(new Label(text.get("files.empty")));
        attachments.setCellFactory(list -> new ListCell<>() {
            @Override protected void updateItem(FileDto file, boolean empty) {
                super.updateItem(file, empty);
                setText(empty || file == null ? null : file.getType() + " · " + file.getLabel());
            }
        });
        Button open = new Button(text.get("button.document"));
        open.disableProperty().bind(attachments.getSelectionModel().selectedItemProperty().isNull());
        open.setOnAction(event -> {
            FileDto file = attachments.getSelectionModel().getSelectedItem();
            if (file.getFile() == null || !file.getFile().isFile()) showError(text.get("error.document.title"), text.get("error.document.message"));
            else getHostServices().showDocument(file.getFile().toURI().toString());
        });
        objectDetails.setId("objectDetails");
        VBox detailContent = new VBox(10, objectDetails, attachments, open);
        VBox.setVgrow(objectDetails, Priority.ALWAYS);
        VBox detailPanel = panel(text.get("panel.object"), text.get("panel.object.help"), detailContent);
        detailPanel.setMinWidth(230);
        SplitPane split = new SplitPane(resultPanel, detailPanel);
        split.setDividerPositions(.72);
        return split;
    }

    private Node networkPanel() {
        TextField search = new TextField();
        search.setPromptText(text.get("network.filter"));
        search.setId("networkFilter");
        FilteredList<InterceptorNetworkInspector.Exchange> filtered = new FilteredList<>(exchanges);
        search.textProperty().addListener((observable, oldValue, value) -> filtered.setPredicate(exchange -> (exchange.method() + " " + exchange.url() + " " + exchange.statusText(text)).toLowerCase(Locale.ROOT).contains(value.toLowerCase(Locale.ROOT))));
        SortedList<InterceptorNetworkInspector.Exchange> sorted = new SortedList<>(filtered);
        sorted.comparatorProperty().bind(networkTable.comparatorProperty());
        networkTable.setItems(sorted);
        networkTable.setId("networkTable");
        networkTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        networkTable.setPlaceholder(new Label(text.get("network.placeholder")));
        column(networkTable, "#", 40, value -> Long.toString(value.id()));
        column(networkTable, text.get("column.method"), 70, InterceptorNetworkInspector.Exchange::method);
        column(networkTable, text.get("column.status"), 65, exchange -> exchange.statusText(text));
        column(networkTable, "URL", 320, InterceptorNetworkInspector.Exchange::url);
        column(networkTable, text.get("column.time"), 80, value -> value.status() == null ? "…" : value.milliseconds() + " ms");
        column(networkTable, text.get("column.size"), 70, value -> value.bytes() < 0 ? "—" : value.bytes() + " B");
        Button inspect = new Button(text.get("button.inspect"));
        inspect.disableProperty().bind(networkTable.getSelectionModel().selectedItemProperty().isNull());
        inspect.setOnAction(event -> inspectExchange(networkTable.getSelectionModel().getSelectedItem()));
        networkTable.setOnMouseClicked(event -> {
            if (event.getClickCount() == 2 && networkTable.getSelectionModel().getSelectedItem() != null) inspectExchange(networkTable.getSelectionModel().getSelectedItem());
        });
        HBox tools = new HBox(10, search, inspect);
        HBox.setHgrow(search, Priority.ALWAYS);
        VBox content = new VBox(10, tools, networkTable);
        VBox.setVgrow(networkTable, Priority.ALWAYS);
        return panel(text.get("panel.network"), text.get("panel.network.help"), content);
    }

    private Node logPanel() {
        logs.setId("logs");
        logs.getStyleClass().add("log-view");
        ComboBox<String> level = new ComboBox<>();
        level.getItems().addAll("ALL", "FINE", "INFO", "WARNING", "SEVERE");
        level.setValue("INFO");
        level.setOnAction(event -> Logger.getLogger("").setLevel(Level.parse(level.getValue())));
        followLogs.setSelected(true);
        Button clear = new Button(text.get("button.clear"));
        clear.setOnAction(event -> logs.clear());
        HBox tools = new HBox(10, level, followLogs, spacer(), clear);
        tools.setAlignment(Pos.CENTER_LEFT);
        VBox content = new VBox(10, tools, logs);
        VBox.setVgrow(logs, Priority.ALWAYS);
        return panel(text.get("panel.logs"), text.get("panel.logs.help"), content);
    }

    private void inspectExchange(InterceptorNetworkInspector.Exchange selected) {
        if (selected == null) return;
        Dialog<Void> dialog = new Dialog<>();
        dialog.initOwner(window);
        dialog.initModality(Modality.NONE);
        dialog.setTitle("HTTP " + selected.method() + " · " + selected.statusText(text));
        dialog.setHeaderText(selected.method() + " " + selected.url());
        dialog.setResizable(true);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.getDialogPane().getStylesheets().add(getClass().getResource("simulator.css").toExternalForm());
        TextArea summary = textArea("");
        TextArea request = textArea("");
        TextArea response = textArea("");
        WebView htmlPreview = new WebView();
        htmlPreview.setId("htmlResponsePreview");
        htmlPreview.getEngine().setJavaScriptEnabled(false);
        TextArea jsonPreview = textArea("");
        jsonPreview.setId("jsonResponsePreview");
        StackPane previewContent = new StackPane(htmlPreview, jsonPreview);
        Tab previewTab = tab(text.get("tab.preview"), previewContent);
        Button openUrl = new Button(text.get("button.browser"));
        openUrl.setId("openRequestUrl");
        openUrl.setTooltip(new Tooltip(text.get("browser.help")));
        openUrl.setOnAction(event -> {
            InterceptorNetworkInspector.Exchange current = exchanges.stream().filter(exchange -> exchange.id() == selected.id()).findFirst().orElse(selected);
            if (HttpResponsePreview.canOpenUrl(current.method(), current.url())) getHostServices().showDocument(current.url());
        });
        String[] loadedHtml = {null};
        Runnable refresh = () -> {
            InterceptorNetworkInspector.Exchange current = exchanges.stream().filter(exchange -> exchange.id() == selected.id()).findFirst().orElse(selected);
            dialog.setTitle("HTTP " + current.method() + " · " + current.statusText(text));
            boolean html = current.status() != null && HttpResponsePreview.isHtml(current.responseHeaders(), current.responseBody());
            String title = html ? HttpResponsePreview.pageTitle(current.responseBody()) : "";
            summary.setText((html ? text.get("preview.pageTitle", title.isBlank() ? text.get("preview.noTitle") : title) + "\n" : "")
                    + text.get("network.summary", current.date(), current.statusText(text), current.milliseconds(), current.bytes(), current.error()));
            request.setText(current.requestHeaders() + "\n" + current.requestBody());
            response.setText(current.responseHeaders() + "\n" + current.responseBody().replace(InterceptorNetworkInspector.TRUNCATION_NOTICE, text.get("preview.truncated")));
            String json = !html && current.status() != null ? HttpResponsePreview.formattedJson(current.responseBody()) : null;
            previewTab.setDisable(!html && json == null);
            openUrl.setDisable(!HttpResponsePreview.canOpenUrl(current.method(), current.url()));
            htmlPreview.setVisible(html);
            htmlPreview.setManaged(html);
            jsonPreview.setVisible(!html);
            jsonPreview.setManaged(!html);
            jsonPreview.setText(json == null ? "" : json);
            if (html && previewTab.isSelected() && !Objects.equals(loadedHtml[0], current.responseBody())) {
                loadedHtml[0] = current.responseBody();
                htmlPreview.getEngine().loadContent(HttpResponsePreview.render(redactor.body(current.responseBody()), text), "text/html");
            }
        };
        javafx.collections.ListChangeListener<InterceptorNetworkInspector.Exchange> updates = change -> refresh.run();
        exchanges.addListener(updates);
        dialog.setOnHidden(event -> {
            exchanges.removeListener(updates);
            htmlPreview.getEngine().load(null);
        });
        refresh.run();
        TabPane details = tabs(tab(text.get("tab.summary"), summary), tab(text.get("tab.request"), request), tab(text.get("tab.response"), response), previewTab);
        // TabPane selection changes before Tab.isSelected(); load after the tab itself becomes selected.
        previewTab.selectedProperty().addListener((observable, oldValue, selectedPreview) -> {
            if (selectedPreview) refresh.run();
        });
        details.setPrefSize(900, 560);
        VBox content = new VBox(10, new HBox(openUrl), details);
        VBox.setVgrow(details, Priority.ALWAYS);
        dialog.getDialogPane().setContent(content);
        localizeButtons(dialog);
        dialog.show();
    }

    private void showAbout() {
        Dialog<Void> dialog = new Dialog<>();
        dialog.initOwner(window);
        dialog.initModality(Modality.NONE);
        dialog.setTitle(text.get("button.about"));
        dialog.setHeaderText(text.get("about.title"));
        ImageView icon = new ImageView(new Image(Objects.requireNonNull(getClass().getResource("icon-tibu.png")).toExternalForm()));
        icon.setFitWidth(96);
        icon.setFitHeight(96);
        icon.setPreserveRatio(true);
        icon.setSmooth(true);
        dialog.setGraphic(icon);
        dialog.setResizable(true);
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        dialog.getDialogPane().getStylesheets().add(getClass().getResource("simulator.css").toExternalForm());
        TextArea information = textArea(text.get("about.content", MAX_REQUESTS, directory.resolve("state.json").toAbsolutePath(), directory.resolve("cookies.bin").toAbsolutePath(),
                directory.resolve("downloads").toAbsolutePath(), directory.resolve("scenarios").toAbsolutePath()));
        information.setWrapText(true);
        information.setPrefSize(720, 520);
        dialog.getDialogPane().setContent(information);
        localizeButtons(dialog);
        dialog.show();
    }

    private void showSettings() {
        if (isRunning()) return;
        inputDialog.show(window, inputValues).ifPresent(values -> {
            inputValues = new LinkedHashMap<>(values);
            inputs.protect(inputValues, redactor);
            configured = true;
            setStatus(text.get("status.ready"), "ready");
            try {
                if (savedSettings == null) throw new IOException("Settings storage is unavailable");
                savedSettings.save(inputs.savedValues(inputValues));
                appendLog("INFO", "Collector inputs validated and saved encrypted.");
            } catch (Exception failure) {
                appendLog("WARN", "Inputs could not be saved (" + failure.getClass().getSimpleName() + "). They remain in memory for this session.");
                showError(text.get("error.settings.title"), text.get("error.settings.message"));
            }
        });
    }

    private void startRun(boolean fromScratch, boolean recording) {
        if (isRunning() || openId) return;
        if (!configured) {
            showSettings();
            if (!configured) return;
        }
        stopRequested = false;
        previousProgress = -1;
        started = System.nanoTime();
        exchanges.clear();
        networkQueue.clear();
        requestTotal = 0;
        requestCount.setText("0");
        progress.setProgress(0);
        progressLabel.setText("0%");
        setBusy(true);
        if (recording) recordingAnimation.playFromStart();
        setStatus(recording ? text.get("status.recording") : fromScratch ? text.get("status.fresh") : text.get("status.collecting"), recording ? "recording" : "running");
        Map<String, Object> values = new LinkedHashMap<>(inputValues);
        worker = new Thread(() -> collect(fromScratch, recording, values), "tibu-collect");
        worker.start();
    }

    private void collect(boolean fromScratch, boolean recording, Map<String, Object> values) {
        Path scenario = null;
        CollectState state = null;
        boolean complete = false;
        Throwable failure = null;
        CookieJarPersistent cookies = null;
        try {
            Files.createDirectories(directory);
            Path stateFile = directory.resolve("state.json");
            Path cookiesFile = directory.resolve("cookies.bin");
            String identity = inputs.identity(values);
            if (fromScratch) {
                Files.deleteIfExists(stateFile);
                Files.deleteIfExists(cookiesFile);
                appendLog("INFO", "Starting fresh: no previous cookies, settings, accounts or recurring payments.");
            }
            state = CollectState.load(stateFile);
            if (!identity.equals(state.getIdentity())) {
                state = new CollectState();
                Files.deleteIfExists(cookiesFile);
                appendLog("INFO", "Input identity changed or no previous state exists. Using an empty session.");
            }
            state.setIdentity(identity);
            cookies = new CookieJarPersistent(cookiesFile.toFile());
            OkHttpClient client = new OkHttpClient.Builder().cookieJar(cookies).addNetworkInterceptor(new InterceptorNetworkInspector(redactor, networkQueue::add, text))
                    .connectTimeout(java.time.Duration.ofSeconds(30)).readTimeout(java.time.Duration.ofSeconds(60)).callTimeout(java.time.Duration.ofSeconds(120)).build();
            InternetProviderOkHttp internet = new InternetProviderOkHttp(client).downloadDir(directory.resolve("downloads").toFile()).rateLimiter(2);
            if (recording) {
                internet.harDir(directory.resolve("scenarios").toFile());
                scenario = internet.getHarDir().toPath().toAbsolutePath();
                appendLog("INFO", "Recording HAR scenario: " + scenario);
            }
            CollectorPlugin collector = factory.get();
            activeCollector = collector;
            collector.init(internet, counterpartyProvider(), this::requestOtp, new PDFToolsProviderPDFBox(), new HashMap<>(state.getSettings()), state.getAccounts(), state.getRecurringPayments());
            inputs.apply(collector, values);
            for (MessageDto message : collector.validate()) {
                appendLog(message.getType().toString(), localizedMessage(message));
                if (message.getType() == MessageDto.MessageType.ERROR) throw new IllegalArgumentException("Collector validation failed");
            }
            if (stopRequested) collector.stop();
            else complete = collector.collect();
        } catch (Exception | LinkageError | AssertionError | ServiceConfigurationError | StackOverflowError exception) {
            failure = exception;
            if (exception instanceof MessagesException messagesException) {
                messagesException.getMessages().getAllMessages().forEach(message -> appendLog("ERROR", localizedMessage(message)));
            }
            appendLog("ERROR", stackTrace(exception));
        } finally {
            if (state != null) {
                try {
                    if (activeCollector != null) state.update(activeCollector);
                    state.save(directory.resolve("state.json"));
                    if (cookies != null) cookies.save();
                    appendLog("INFO", "Local state saved. Accounts: " + state.getAccounts().size() + ", transactions: " + state.getTransactions().size() + ", recurring payments: " + state.getRecurringPayments().size());
                } catch (Exception exception) {
                    failure = exception;
                    appendLog("ERROR", "State could not be saved: " + exception.getClass().getSimpleName());
                }
            }
            if (activeCollector instanceof JavaScriptCollector javascript) {
                try {
                    javascript.close();
                } catch (RuntimeException exception) {
                    failure = exception;
                    appendLog("ERROR", "JavaScript runtime could not be closed: " + exception.getClass().getSimpleName());
                }
            }
            CollectState result = state;
            boolean finished = complete;
            Throwable error = failure;
            Path recordedScenario = scenario;
            if (recordedScenario != null) appendLog("INFO", "HAR scenario saved (including partial requests if stopped or failed): " + recordedScenario);
            Platform.runLater(() -> finishRun(result, finished, error, recordedScenario));
        }
    }

    private void finishRun(CollectState state, boolean complete, Throwable failure, Path scenario) {
        recordingAnimation.stop();
        recordIcon.setOpacity(1);
        if (scenario != null) {
            String outcome = text.get(failure != null ? "outcome.failed" : stopRequested ? "outcome.stopped" : complete ? "outcome.complete" : "outcome.paused");
            scenarioLink.setText(text.get("scenario.saved", scenario.getFileName(), outcome));
            scenarioLink.setTooltip(new Tooltip(scenario.toString()));
            scenarioLink.setOnAction(event -> getHostServices().showDocument(scenario.toUri().toString()));
            scenarioLink.setVisible(true);
            scenarioLink.setManaged(true);
        }
        refreshDiagnostics();
        if (state != null) showResults(state);
        CollectorPlugin collector = activeCollector;
        if (collector != null) showProgress(collector.getProgress());
        if (complete && collector != null && collector.getProgress() != 100) appendLog("WARN", "Collect returned true but progress is not 100%.");
        activeCollector = null;
        worker = null;
        setBusy(false);
        if (failure != null) {
            setStatus(text.get("status.failed"), "error");
            if (!closing) {
                Alert error = new Alert(Alert.AlertType.ERROR, text.get("error.collect.message", failure.getClass().getSimpleName()), ButtonType.OK);
                error.initOwner(window);
                error.setTitle(text.get("error.collect.title"));
                error.setHeaderText(text.get("error.collect.header"));
                localizeButtons(error);
                error.show();
            }
        }
        else if (stopRequested) setStatus(text.get("status.stopped"), "warning");
        else if (complete) setStatus(text.get("status.complete"), "ready");
        else setStatus(text.get("status.paused"), "warning");
        if (closing) Platform.exit();
    }

    private void requestStop() {
        stopRequested = true;
        stopButton.setDisable(true);
        setStatus(text.get("status.stopping"), "warning");
        if (activePrompt != null) activePrompt.close();
        CollectorPlugin collector = activeCollector;
        if (collector != null) {
            try {
                collector.stop();
            } catch (RuntimeException exception) {
                appendLog("ERROR", "stop() failed: " + exception.getClass().getSimpleName());
            }
        }
        appendLog("INFO", "Stop requested. The worker is not interrupted; waiting for collect() to return.");
    }

    private void showResults(CollectState state) {
        Map<String, TreeItem<FinancialRow>> parents = new LinkedHashMap<>();
        accountRoot.getChildren().clear();
        for (AccountDto account : state.getAccounts()) {
            TreeItem<FinancialRow> item = new TreeItem<>(new FinancialRow(account));
            item.setExpanded(true);
            parents.put(account.getUuid(), item);
            accountRoot.getChildren().add(item);
        }
        TreeItem<FinancialRow> missing = new TreeItem<>(new FinancialRow(text.get("accounts.missing")));
        missing.setExpanded(true);
        for (TransactionDto transaction : state.getTransactions()) {
            TreeItem<FinancialRow> parent = parents.getOrDefault(transaction.getAccountUuid(), missing);
            parent.getChildren().add(new TreeItem<>(new FinancialRow(transaction)));
        }
        if (!missing.getChildren().isEmpty()) {
            accountRoot.getChildren().add(missing);
            appendLog("WARN", "Some transactions reference an account UUID not returned by the collector.");
        }
        Map<String, Boolean> expandedPlans = new HashMap<>();
        for (TreeItem<FinancialRow> item : recurringRoot.getChildren()) {
            if (item.getValue().value instanceof RecurringPaymentDto plan) expandedPlans.put(plan.getUuid(), item.isExpanded());
        }
        recurringRoot.getChildren().clear();
        Map<String, TreeItem<FinancialRow>> plans = new LinkedHashMap<>();
        for (RecurringPaymentDto plan : state.getRecurringPayments()) {
            TreeItem<FinancialRow> item = new TreeItem<>(new FinancialRow(plan));
            item.setExpanded(expandedPlans.getOrDefault(plan.getUuid(), false));
            plans.put(plan.getUuid(), item);
            recurringRoot.getChildren().add(item);
        }
        List<TransactionDto> ordered = new ArrayList<>(state.getTransactions());
        ordered.sort(Comparator.comparing(TransactionDto::getDateTransaction, Comparator.nullsLast(Date::compareTo))
                .thenComparing(TransactionDto::getId, Comparator.nullsLast(String::compareTo)));
        int unmatched = 0;
        for (TransactionDto transaction : ordered) {
            if (transaction.getRecurrentPaymentUuid() == null) continue;
            TreeItem<FinancialRow> parent = plans.get(transaction.getRecurrentPaymentUuid());
            if (parent != null && Objects.equals(((RecurringPaymentDto) parent.getValue().value).getAccountUuid(), transaction.getAccountUuid())) {
                parent.getChildren().add(new TreeItem<>(new FinancialRow(transaction)));
            } else {
                unmatched++;
            }
        }
        if (unmatched > 0) appendLog("WARN", unmatched + " transactions reference an unknown recurring payment or a different account UUID.");
        accountCount.setText(Integer.toString(state.getAccounts().size()));
        transactionCount.setText(Integer.toString(state.getTransactions().size()));
        recurringCount.setText(Integer.toString(state.getRecurringPayments().size()));
    }

    private void showObject(Object value) {
        objectDetails.setText(redactor.body(CollectState.formatObject(value)));
        attachments.getItems().clear();
        if (value instanceof TransactionDto transaction) {
            attachments.getItems().addAll(transaction.getFiles());
            transaction.getItems().forEach(item -> attachments.getItems().addAll(item.getFiles()));
        }
    }

    private void refreshDiagnostics() {
        StringBuilder incoming = new StringBuilder();
        for (int index = 0; index < 250; index++) {
            String line = logQueue.poll();
            if (line == null) break;
            incoming.append(redactor.text(line));
        }
        if (!incoming.isEmpty()) {
            if (logs.getText().equals(text.get("logs.placeholder"))) logs.clear();
            logs.appendText(incoming.toString());
            if (logs.getLength() > MAX_LOG_CHARACTERS) logs.deleteText(0, logs.getLength() - MAX_LOG_CHARACTERS);
            if (followLogs.isSelected()) logs.positionCaret(logs.getLength());
        }
        for (int count = 0; count < 250; count++) {
            InterceptorNetworkInspector.Exchange exchange = networkQueue.poll();
            if (exchange == null) break;
            int existing = -1;
            for (int index = 0; index < exchanges.size(); index++) if (exchanges.get(index).id() == exchange.id()) existing = index;
            if (existing >= 0) exchanges.set(existing, exchange);
            else {
                exchanges.add(exchange);
                if (exchange.status() == null) requestTotal++;
            }
            if (exchanges.size() > MAX_REQUESTS) exchanges.removeFirst();
        }
        requestCount.setText(Long.toString(requestTotal));
        CollectorPlugin collector = activeCollector;
        if (isRunning()) {
            long seconds = (System.nanoTime() - started) / 1_000_000_000;
            elapsed.setText(String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60));
            if (collector != null) {
                try {
                    showProgress(collector.getProgress());
                } catch (RuntimeException failure) {
                    appendLog("ERROR", "Cannot read collector progress: " + failure.getClass().getSimpleName());
                }
            }
        }
    }

    private void showProgress(int value) {
        if (value == previousProgress) return;
        if (value < 0 || value > 100) appendLog("WARN", "Invalid progress " + value + "; expected 0 to 100.");
        else if (previousProgress >= 0 && value < previousProgress) appendLog("WARN", "Progress decreased from " + previousProgress + " to " + value + ".");
        previousProgress = value;
        progress.setProgress(Math.max(0, Math.min(100, value)) / 100.0);
        progressLabel.setText(value + "%");
    }

    private String requestOtp(OTPProvider.Channel channel, String keyword, String pattern, String prompt) {
        return askOnFxThread(() -> {
            TextInputDialog dialog = new TextInputDialog();
            dialog.setTitle(text.get("otp.title", channel));
            dialog.setHeaderText(keyword + " · " + channel);
            dialog.setContentText(message(prompt, prompt == null ? text.get("otp.prompt") : prompt));
            dialog.initOwner(window);
            dialog.initModality(Modality.NONE);
            if (pattern != null && !pattern.isBlank()) {
                dialog.getEditor().setPromptText(text.get("otp.format", pattern));
                dialog.getDialogPane().lookupButton(ButtonType.OK).addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
                    if (!dialog.getEditor().getText().matches(pattern)) {
                        dialog.getEditor().setStyle("-fx-border-color: #cc4455;");
                        event.consume();
                    }
                });
            }
            localizeButtons(dialog);
            activePrompt = dialog;
            String code = stopRequested ? null : dialog.showAndWait().orElse(null);
            activePrompt = null;
            redactor.remember(code);
            return code;
        });
    }

    private CounterpartyProvider counterpartyProvider() {
        return new CounterpartyProvider() {
            @Override public String find(String key, String value) { return findCounterparty(key, value); }
            @Override public String find(String key, Double value) { return findCounterparty(key, Objects.toString(value, "")); }
        };
    }

    private String findCounterparty(String key, String value) {
        String lookup = key + "=" + value;
        if (counterparties.containsKey(lookup)) return counterparties.get(lookup);
        String uuid = askOnFxThread(() -> {
            TextInputDialog dialog = new TextInputDialog();
            dialog.initOwner(window);
            dialog.initModality(Modality.NONE);
            dialog.setTitle(text.get("counterparty.title"));
            dialog.setHeaderText(text.get("counterparty.prompt"));
            dialog.setContentText(lookup);
            dialog.getDialogPane().lookupButton(ButtonType.OK).addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
                try {
                    String text = dialog.getEditor().getText().trim();
                    if (!UUID.fromString(text).toString().equalsIgnoreCase(text)) throw new IllegalArgumentException();
                } catch (IllegalArgumentException failure) {
                    dialog.getEditor().setStyle("-fx-border-color: #cc4455;");
                    event.consume();
                }
            });
            localizeButtons(dialog);
            activePrompt = dialog;
            String answer = stopRequested ? null : dialog.showAndWait().map(String::trim).orElse(null);
            activePrompt = null;
            return answer;
        });
        if (uuid != null) counterparties.put(lookup, uuid);
        return uuid;
    }

    private <T> T askOnFxThread(Callable<T> question) {
        if (stopRequested) return null;
        FutureTask<T> task = new FutureTask<>(question);
        Platform.runLater(task);
        try {
            return task.get();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException failure) {
            appendLog("ERROR", "Input dialog failed: " + failure.getCause().getClass().getSimpleName());
            return null;
        }
    }

    private void installLogging() {
        Logger root = Logger.getLogger("");
        originalLevel = root.getLevel();
        originalHandlers = root.getHandlers();
        for (Handler handler : originalHandlers) root.removeHandler(handler);
        logHandler = new Handler() {
            private final java.util.logging.Formatter formatter = new SimpleFormatter();
            @Override public void publish(LogRecord record) {
                if (!isLoggable(record)) return;
                String line = CLOCK.format(record.getInstant()) + "  " + record.getLevel() + "  " + record.getLoggerName() + " · " + formatter.formatMessage(record) + "\n";
                if (record.getThrown() != null) line += stackTrace(record.getThrown());
                if (logQueue.size() < 5000) logQueue.add(redactor.text(line));
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logHandler.setLevel(Level.ALL);
        root.setLevel(Level.INFO);
        root.addHandler(logHandler);
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new PrintStream(logOutput("STDOUT"), true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(logOutput("STDERR"), true, StandardCharsets.UTF_8));
    }

    private OutputStream logOutput(String level) {
        return new OutputStream() {
            private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            @Override public synchronized void write(int value) {
                if (value == '\n' || buffer.size() >= 8192) {
                    appendLog(level, buffer.toString(StandardCharsets.UTF_8));
                    buffer.reset();
                } else buffer.write(value);
            }
            @Override public synchronized void flush() {
                if (buffer.size() > 0) {
                    appendLog(level, buffer.toString(StandardCharsets.UTF_8));
                    buffer.reset();
                }
            }
        };
    }

    // Keep startup diagnostics visible even when the window cannot open and stderr is redirected.
    private void startupLog(String level, String text) {
        String safeText = redactor.text(text);
        PrintStream terminal = originalErr == null ? System.err : originalErr;
        terminal.println(CLOCK.format(Instant.now()) + "  " + level + "  " + safeText);
        appendLog(level, safeText);
    }

    private void appendLog(String level, String text) {
        if (logQueue.size() < 5000) logQueue.add(CLOCK.format(Instant.now()) + "  " + level + "  " + redactor.text(text) + "\n");
    }

    @Override
    public void stop() {
        if (pulse != null) pulse.stop();
        if (recordingAnimation != null) recordingAnimation.stop();
        if (logHandler != null) {
            Logger root = Logger.getLogger("");
            root.removeHandler(logHandler);
            for (Handler handler : originalHandlers) root.addHandler(handler);
            root.setLevel(originalLevel);
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        if (shutdownHook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM shutdown has already started.
            }
        }
    }

    private void setBusy(boolean busy) {
        run.setDisable(busy || openId);
        record.setDisable(busy || openId);
        scratch.setDisable(busy || openId);
        settingsButton.setDisable(busy || openId);
        stopButton.setDisable(!busy);
    }

    private boolean isRunning() {
        return worker != null && worker.isAlive();
    }

    private void setStatus(String text, String kind) {
        status.setText(text);
        status.getStyleClass().setAll("status", "status-" + kind);
    }

    private String message(String key, String fallback) {
        return messages != null && key != null && messages.containsKey(key) ? messages.getString(key) : fallback;
    }

    private String localizedMessage(MessageDto message) {
        String pattern = message(message.getMessageKey(), message.getMessageKey());
        try {
            return (message.getFieldName() == null ? "" : message.getFieldName() + ": ") + MessageFormat.format(pattern, message.getMessageArguments());
        } catch (IllegalArgumentException failure) {
            return pattern;
        }
    }

    private static String stackTrace(Throwable failure) {
        StringWriter text = new StringWriter();
        failure.printStackTrace(new PrintWriter(text));
        return text.toString();
    }

    private void showError(String title, String message) {
        Alert alert = new Alert(Alert.AlertType.ERROR, message, ButtonType.CLOSE);
        alert.initOwner(window);
        alert.setTitle(title);
        localizeButtons(alert);
        alert.showAndWait();
    }

    private void localizeButtons(Dialog<?> dialog) {
        for (ButtonType type : dialog.getDialogPane().getButtonTypes()) {
            String key = type == ButtonType.CANCEL ? "button.cancel" : type == ButtonType.CLOSE ? "button.close" : type == ButtonType.OK ? "button.ok" : null;
            if (key != null && dialog.getDialogPane().lookupButton(type) instanceof Button button) button.setText(text.get(key));
        }
    }

    private static TextArea textArea(String text) {
        TextArea area = new TextArea(text);
        area.setEditable(false);
        area.setWrapText(false);
        area.getStyleClass().add("inspector-text");
        return area;
    }

    private static Region spacer() {
        Region region = new Region();
        HBox.setHgrow(region, Priority.ALWAYS);
        return region;
    }

    private static VBox panel(String title, String description, Node content) {
        Label heading = new Label(title);
        heading.getStyleClass().add("panel-title");
        Label hint = new Label(description);
        hint.setWrapText(true);
        hint.getStyleClass().add("muted");
        VBox panel = new VBox(8, heading, hint, content);
        panel.getStyleClass().add("panel");
        panel.setMinHeight(120);
        VBox.setVgrow(content, Priority.ALWAYS);
        return panel;
    }

    private static Tab tab(String name, Node node) {
        return new Tab(name, node);
    }

    private static TabPane tabs(Tab... tabs) {
        TabPane pane = new TabPane(tabs);
        pane.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        return pane;
    }

    private static <T> void column(TableView<T> table, String name, double width, Function<T, String> text) {
        TableColumn<T, String> column = new TableColumn<>(name);
        column.setPrefWidth(width);
        column.setCellValueFactory(cell -> new ReadOnlyStringWrapper(Objects.toString(text.apply(cell.getValue()), "")));
        table.getColumns().add(column);
    }

    private static void treeColumn(TreeTableView<FinancialRow> table, String name, double width, Function<FinancialRow, String> text) {
        TreeTableColumn<FinancialRow, String> column = new TreeTableColumn<>(name);
        column.setPrefWidth(width);
        column.setCellValueFactory(cell -> new ReadOnlyStringWrapper(Objects.toString(text.apply(cell.getValue().getValue()), "")));
        table.getColumns().add(column);
    }

    private static String date(Date value) {
        return value == null ? "" : DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(value.toInstant());
    }

    private record FinancialRow(Object value) {
        String label() {
            return value instanceof AccountDto account ? account.getLabel() : value instanceof TransactionDto transaction ? transaction.getLabel()
                    : value instanceof RecurringPaymentDto plan ? plan.getLabel() : value.toString();
        }
        String id() {
            return value instanceof AccountDto account ? account.getId() : value instanceof TransactionDto transaction ? transaction.getId()
                    : value instanceof RecurringPaymentDto plan ? plan.getId() : "";
        }
        String type() {
            return value instanceof AccountDto account ? Objects.toString(account.getType(), "") : value instanceof TransactionDto transaction ? Objects.toString(transaction.getType(), "") : "";
        }
        String date() {
            return value instanceof TransactionDto transaction ? SimulatorWindow.date(transaction.getDateTransaction())
                    : value instanceof RecurringPaymentDto plan ? SimulatorWindow.date(plan.getDateStart()) : "";
        }
        String state() {
            return value instanceof AccountDto account ? account.isSyncEnabled() ? SimulatorMessages.system().get("account.syncOn") : SimulatorMessages.system().get("account.syncOff")
                    : value instanceof TransactionDto transaction ? Objects.toString(transaction.getState(), "")
                    : value instanceof RecurringPaymentDto plan ? Objects.toString(plan.getState(), "") : "";
        }
        String amount() {
            if (value instanceof AccountDto account) return String.format(Locale.getDefault(Locale.Category.FORMAT), "%,.2f %s", account.getCurrentBalance(), account.getCurrencyCode());
            if (value instanceof TransactionDto transaction) return String.format(Locale.getDefault(Locale.Category.FORMAT), "%,.2f %s", transaction.getAmount(), transaction.getCurrencyCode());
            if (value instanceof RecurringPaymentDto plan) return plan.getExpectedAmount() == null ? SimulatorMessages.system().get("amount.variable") : String.format(Locale.getDefault(Locale.Category.FORMAT), "%,.2f", plan.getExpectedAmount());
            return "";
        }
        String accountUuid() {
            return value instanceof RecurringPaymentDto plan ? plan.getAccountUuid() : value instanceof TransactionDto transaction ? transaction.getAccountUuid() : "";
        }
        String recurrence() {
            return value instanceof RecurringPaymentDto plan ? plan.getRecurrenceInterval() + " " + plan.getRecurrenceUnit() : "";
        }
        String endDate() {
            return value instanceof RecurringPaymentDto plan ? SimulatorWindow.date(plan.getDateEnd()) : "";
        }
        String files() {
            return value instanceof TransactionDto transaction ? Integer.toString(transaction.getFiles().size()) : "";
        }
    }
}
