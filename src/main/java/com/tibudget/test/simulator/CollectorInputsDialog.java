package com.tibudget.test.simulator;

import com.tibudget.api.Input;
import com.tibudget.test.runner.CollectorInputs;
import com.tibudget.test.runner.CollectorInputs.Property;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Window;

import java.util.*;

/**
 * Show a JavaFX form for the inputs described by {@link CollectorInputs}.
 */
final class CollectorInputsDialog {
    private final CollectorInputs inputs;
    private final ResourceBundle messages;
    private final SimulatorMessages interfaceText;

    CollectorInputsDialog(CollectorInputs inputs, ResourceBundle messages, SimulatorMessages interfaceText) {
        this.inputs = inputs;
        this.messages = messages;
        this.interfaceText = interfaceText;
    }

    Optional<Map<String, Object>> show(Window owner, Map<String, Object> previous) {
        Dialog<Map<String, Object>> dialog = new Dialog<>();
        dialog.setTitle(interfaceText.get("inputs.title"));
        dialog.initOwner(owner);
        dialog.setHeaderText(interfaceText.get("inputs.header"));
        dialog.setResizable(true);
        dialog.getDialogPane().getStylesheets().add(Objects.requireNonNull(getClass().getResource("simulator.css")).toExternalForm());
        ButtonType save = new ButtonType(interfaceText.get("inputs.save"), ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(save, new ButtonType(interfaceText.get("button.cancel"), ButtonBar.ButtonData.CANCEL_CLOSE));
        VBox form = new VBox(14);
        form.setFillWidth(true);
        Label explanation = new Label(interfaceText.get("inputs.storage"));
        explanation.setWrapText(true);
        explanation.getStyleClass().add("muted");
        form.getChildren().add(explanation);
        Map<Property, Node> editors = new LinkedHashMap<>();
        Map<Property, VBox> rows = new LinkedHashMap<>();
        for (Property property : inputs.properties()) {
            Object value = previous.containsKey(property.name()) ? previous.get(property.name()) : property.defaultValue();
            Node editor;
            if (property.type() == boolean.class || property.type() == Boolean.class) {
                CheckBox check = new CheckBox(interfaceText.get("inputs.enabled"));
                check.setSelected(Boolean.TRUE.equals(value));
                editor = check;
            } else if (!property.choices().isEmpty()) {
                ComboBox<Object> select = new ComboBox<>();
                select.getItems().addAll(property.choices());
                select.setConverter(new javafx.util.StringConverter<>() {
                    @Override
                    public String toString(Object choice) {
                        return choice == null ? "" : message("form.label." + property.name() + "." + choice, choice.toString());
                    }

                    @Override
                    public Object fromString(String label) {
                        throw new UnsupportedOperationException("Choice inputs are not editable");
                    }
                });
                select.setValue(value);
                select.setMaxWidth(Double.MAX_VALUE);
                editor = select;
            } else {
                TextField text = property.input().password() ? new PasswordField() : new TextField();
                String display = value instanceof java.util.Date date ? Long.toString(date.getTime())
                        : value instanceof com.tibudget.dto.AccountDto ? inputs.savedValues(Map.of(property.name(), value)).get(property.name()).toString()
                        : value == null ? "" : value.toString();
                text.setText(display);
                text.setPromptText(property.type() == String.class ? interfaceText.get("inputs.enter", property.name()) : property.type().getSimpleName());
                editor = text;
            }
            editor.setId("input-" + property.name());
            Label label = new Label(message("form.label." + property.name(), property.name()) + (property.input().required() ? " *" : ""));
            label.getStyleClass().add("field-label");
            label.setLabelFor(editor);
            VBox row = new VBox(6, label, editor);
            String help = message("form.tooltip." + property.name(), "");
            if (!help.isBlank()) {
                Label hint = new Label(help);
                hint.setWrapText(true);
                hint.getStyleClass().add("muted");
                row.getChildren().add(hint);
            }
            rows.put(property, row);
            editors.put(property, editor);
            form.getChildren().add(row);
        }
        Runnable visibility = () -> rows.forEach((property, row) -> {
            boolean visible = true;
            if (!property.input().fieldset().isEmpty()) {
                for (Map.Entry<Property, Node> entry : editors.entrySet()) {
                    if (!(entry.getValue() instanceof CheckBox check)) continue;
                    Input condition = entry.getKey().input();
                    if (Arrays.asList(condition.hideFieldset()).contains(property.input().fieldset()) && check.isSelected()) visible = false;
                    if (Arrays.asList(condition.showFieldset()).contains(property.input().fieldset()) && !check.isSelected()) visible = false;
                }
            }
            row.setVisible(visible);
            row.setManaged(visible);
        });
        editors.values().forEach(editor -> {
            if (editor instanceof CheckBox check) check.selectedProperty().addListener((observable, oldValue, value) -> visibility.run());
        });
        visibility.run();
        Label error = new Label();
        error.setWrapText(true);
        error.getStyleClass().add("error-text");
        form.getChildren().add(error);
        ScrollPane scroll = new ScrollPane(form);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportWidth(470);
        scroll.setPrefViewportHeight(Math.min(520, 130 + inputs.properties().size() * 100));
        dialog.getDialogPane().setContent(scroll);
        Map<String, Object> accepted = new LinkedHashMap<>();
        dialog.getDialogPane().lookupButton(save).addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            try {
                Map<String, Object> values = new LinkedHashMap<>();
                for (Property property : inputs.properties()) {
                    if (!rows.get(property).isVisible()) continue;
                    Node editor = editors.get(property);
                    Object value;
                    if (editor instanceof CheckBox check) value = check.isSelected();
                    else if (editor instanceof ComboBox<?> select) value = select.getValue();
                    else value = CollectorInputs.convert(((TextField) editor).getText(), property.type(), property.input());
                    if (property.input().required() && (value == null || value instanceof String text && text.isBlank())) throw new IllegalArgumentException("Required input: " + property.name());
                    values.put(property.name(), value);
                }
                inputs.validate(values);
                accepted.putAll(values);
            } catch (Exception failure) {
                error.setText(interfaceText.inputError(failure));
                event.consume();
            }
        });
        dialog.setResultConverter(button -> button == save ? accepted : null);
        return dialog.showAndWait();
    }

    private String message(String key, String fallback) {
        return messages != null && messages.containsKey(key) ? messages.getString(key) : fallback;
    }
}
