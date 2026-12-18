package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.event.ActionEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.table.AbstractTableModel;

import org.openstreetmap.josm.gui.ExtendedDialog;
import org.openstreetmap.josm.tools.ColorHelper;
import org.openstreetmap.josm.tools.Logging;
import org.openstreetmap.josm.tools.OpenBrowser;

final class ModelManager extends JPanel {
    private static final long serialVersionUID = 1L;
    private final transient ModelFiles files;
    private final transient BooleanSupplier modelInUse;
    private final ModelTable entries = new ModelTable();
    private final JTable table = new JTable(entries);
    private final JButton install = new JButton(tr("Install"));
    private final JButton delete = new JButton(tr("Delete…"));
    private final JButton open = new JButton(tr("Open Model Folder"));
    private final JButton gpuRuntimeAction = new JButton();
    private final JLabel cpuSupport = new JLabel();
    private final JLabel gpuSupport = new JLabel();
    private final JButton cancel = new JButton(tr("Cancel"));
    private final JProgressBar progress = new JProgressBar();
    private final JPanel transfer = new JPanel(new BorderLayout(6, 0));
    private transient AtomicBoolean stopTransfer;

    ModelManager(ModelFiles files, BooleanSupplier modelInUse) {
        super(new BorderLayout(0, 8));
        this.files = files;
        this.modelInUse = modelInUse;
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFillsViewportHeight(true);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_ALL_COLUMNS);
        var columns = table.getColumnModel();
        columns.getColumn(0).setPreferredWidth(210);
        for (int i = 1; i < columns.getColumnCount(); i++) columns.getColumn(i).setPreferredWidth(88);
        table.setPreferredScrollableViewportSize(new Dimension(table.getPreferredSize().width,
                Math.max(114, table.getRowHeight() * entries.getRowCount())));
        table.getSelectionModel().addListSelectionListener(event -> updateControls());
        int defaultRow = entries.models.indexOf(DetectionSettings.DEFAULT_MODEL);
        table.setRowSelectionInterval(defaultRow, defaultRow);
        add(new JScrollPane(table), BorderLayout.CENTER);

        install.addActionListener(event -> installSelected());
        delete.addActionListener(event -> deleteSelected());
        open.addActionListener(event -> openFolder());
        gpuRuntimeAction.addActionListener(event -> manageGpuRuntime());
        cancel.addActionListener(event -> cancelTransfer());
        var buttons = new JPanel(new FlowLayout(FlowLayout.LEADING, 6, 0));
        buttons.add(install);
        buttons.add(delete);
        buttons.add(open);
        var system = new JPanel(new FlowLayout(FlowLayout.LEADING, 12, 0));
        system.add(new JLabel(tr("Operating system: {0}", files.gpuRuntime().operatingSystem())));
        system.add(hardwareStatus(tr("CPU:"), cpuSupport));
        system.add(hardwareStatus(tr("GPU:"), gpuSupport));
        var hardware = new JPanel(new BorderLayout(6, 0));
        hardware.add(system, BorderLayout.CENTER);
        hardware.add(gpuRuntimeAction, BorderLayout.LINE_END);
        progress.setStringPainted(true);
        transfer.add(progress, BorderLayout.CENTER);
        transfer.add(cancel, BorderLayout.LINE_END);
        var footer = new JPanel(new BorderLayout(0, 6));
        footer.add(buttons, BorderLayout.NORTH);
        footer.add(hardware, BorderLayout.CENTER);
        footer.add(transfer, BorderLayout.SOUTH);
        add(footer, BorderLayout.SOUTH);
        updateControls();
    }

    private static JPanel hardwareStatus(String title, JLabel status) {
        var panel = new JPanel(new BorderLayout(4, 0));
        panel.add(new JLabel(title), BorderLayout.LINE_START);
        panel.add(status, BorderLayout.CENTER);
        return panel;
    }

    void showDialog(Component parent) {
        refresh();
        if (!modelInUse.getAsBoolean() && stopTransfer == null) {
            new SwingWorker<Void, Void>() {
                @Override
                protected Void doInBackground() {
                    files.gpuRuntime().probe();
                    return null;
                }

                @Override
                protected void done() {
                    refresh();
                }
            }.execute();
        }
        var poll = new Timer(250, event -> updateControls());
        var dialog = new ExtendedDialog(parent, tr("Manage Building Detection Models"), tr("Close")) {
            @Override
            protected void buttonAction(int index, ActionEvent event) {
                if (stopTransfer == null) super.buttonAction(index, event);
                else cancelTransfer();
            }
        };
        poll.start();
        try {
            dialog.setContent(this).setCancelButton(1).showDialog();
        } finally {
            poll.stop();
            cancelTransfer();
        }
    }

    private BuildingModel selectedModel() {
        int row = table.getSelectedRow();
        return row < 0 ? null : entries.models.get(row);
    }

    private void refresh() {
        entries.fireTableRowsUpdated(0, entries.getRowCount() - 1);
        updateControls();
    }

    private void updateControls() {
        var model = selectedModel();
        boolean transferring = stopTransfer != null;
        boolean installed = model != null && files.isInstalled(model);
        install.setEnabled(!transferring && model != null && !installed);
        delete.setEnabled(!transferring && installed && !modelInUse.getAsBoolean());
        var gpuRuntime = files.gpuRuntime();
        var runtime = gpuRuntime.status();
        boolean checking = runtime.gpu() == WebGpuRuntime.State.CHECKING;
        boolean dark = Color.WHITE.equals(ColorHelper.getForegroundColor(getBackground()));
        var available = new Color(dark ? 0x72DF91 : 0x146C2E);
        var unavailable = new Color(dark ? 0xFF8C8A : 0xAA1B24);
        var neutral = UIManager.getColor("Label.foreground");
        cpuSupport.setText(checking ? tr("Checking…") : runtime.cpu() ? tr("Available") : tr("Unavailable"));
        cpuSupport.setForeground(checking ? neutral : runtime.cpu() ? available : unavailable);
        String gpu = switch (runtime.gpu()) {
            case CHECKING -> tr("Checking…");
            case UNSUPPORTED -> tr("Unsupported on this system");
            case NOT_INSTALLED -> tr("Not installed");
            case DAMAGED -> tr("Runtime files invalid");
            case AVAILABLE -> tr("Ready ({0})", runtime.vendors().stream().map(ModelManager::vendorName).collect(Collectors.joining(", ")));
            case UNAVAILABLE -> tr("Unavailable");
            case REMOVAL_PENDING -> tr("Removal pending");
        };
        gpuSupport.setText(gpu);
        gpuSupport.setForeground(checking ? neutral : runtime.gpu() == WebGpuRuntime.State.AVAILABLE ? available : unavailable);
        gpuSupport.setToolTipText(runtime.detail());
        boolean removalPending = runtime.gpu() == WebGpuRuntime.State.REMOVAL_PENDING;
        boolean installedRuntime = gpuRuntime.hasInstallation() || removalPending;
        gpuRuntimeAction.setText(installedRuntime ? tr("Remove GPU Runtime") : tr("Install GPU Runtime"));
        gpuRuntimeAction.setEnabled(!transferring && !modelInUse.getAsBoolean() && !removalPending
                && (installedRuntime ? !checking : runtime.canInstall()));
        transfer.setVisible(transferring);
        cancel.setEnabled(transferring && !stopTransfer.get());
    }

    private void installSelected() {
        var model = selectedModel();
        if (model == null || stopTransfer != null || files.isInstalled(model)) return;
        startDownload(model.toString(), model.fileSize, (cancelled, written) -> files.download(model, cancelled, written));
    }

    private void manageGpuRuntime() {
        var runtime = files.gpuRuntime();
        if (stopTransfer != null || modelInUse.getAsBoolean()) return;
        if (runtime.hasInstallation()) {
            removeGpuRuntime(runtime);
        } else if (runtime.status().canInstall()) {
            startDownload(tr("GPU runtime"), WebGpuRuntime.PACKAGE_SIZE, runtime::download);
        }
    }

    private void removeGpuRuntime(WebGpuRuntime runtime) {
        var choices = new Object[] {tr("Remove"), tr("Cancel")};
        if (JOptionPane.showOptionDialog(this, tr("Remove the GPU runtime from this computer?"), tr("Remove GPU Runtime"),
                JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, choices, choices[1]) != 0) return;
        if (modelInUse.getAsBoolean()) return;
        try {
            runtime.remove();
            if (runtime.status().gpu() == WebGpuRuntime.State.REMOVAL_PENDING) {
                JOptionPane.showMessageDialog(this, runtime.status().detail(), tr("Remove GPU Runtime"), JOptionPane.INFORMATION_MESSAGE);
            }
        } catch (IOException ex) {
            error(tr("Could not remove the GPU runtime. {0}", ex.getMessage()), ex);
        } finally {
            refresh();
        }
    }

    private void startDownload(String name, long size, Download source) {
        var stopped = new AtomicBoolean();
        stopTransfer = stopped;
        progress.setValue(0);
        progress.setString(tr("Downloading {0} | {1}%", name, 0));
        updateControls();
        var worker = new SwingWorker<Void, Void>() {
            @Override
            protected Void doInBackground() throws IOException {
                source.run(stopped::get, written -> setProgress((int) (written * 100 / size)));
                return null;
            }

            @Override
            protected void done() {
                try {
                    get();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ex) {
                    if (!stopped.get()) {
                        var cause = ex.getCause();
                        error(tr("Could not install {0}. {1}", name, cause.getMessage()), cause);
                    }
                } finally {
                    stopTransfer = null;
                    refresh();
                }
            }
        };
        worker.addPropertyChangeListener(event -> {
            if ("progress".equals(event.getPropertyName()) && !stopped.get() && stopTransfer == stopped) {
                int value = (Integer) event.getNewValue();
                progress.setValue(value);
                progress.setString(tr("Downloading {0} | {1}%", name, value));
            }
        });
        worker.execute();
    }

    private void cancelTransfer() {
        if (stopTransfer == null) return;
        stopTransfer.set(true);
        progress.setString(tr("Cancelling…"));
        updateControls();
    }

    private void deleteSelected() {
        var model = selectedModel();
        if (model == null || stopTransfer != null || modelInUse.getAsBoolean() || !files.isInstalled(model)) return;
        var choices = new Object[] {tr("Delete"), tr("Cancel")};
        if (JOptionPane.showOptionDialog(this, tr("Delete the local model {0}?", model), tr("Manage Building Detection Models"),
                JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, choices, choices[1]) != 0) return;
        if (modelInUse.getAsBoolean()) return;
        try {
            files.delete(model);
        } catch (IOException ex) {
            error(tr("Could not delete {0}. {1}", model, ex.getMessage()), ex);
        }
        refresh();
    }

    private void openFolder() {
        try {
            var path = Files.createDirectories(files.directory());
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(path.toFile());
            } else {
                var failure = OpenBrowser.displayUrl(path.toUri());
                if (failure != null) throw new IOException(failure);
            }
        } catch (IOException | UnsupportedOperationException | SecurityException ex) {
            error(tr("Could not open the model folder {0}. {1}", files.directory(), ex.getMessage()), ex);
        }
    }

    private void error(String message, Throwable ex) {
        Logging.error(ex);
        JOptionPane.showMessageDialog(this, message, tr("Manage Building Detection Models"), JOptionPane.ERROR_MESSAGE);
    }

    private static String vendorName(WebGpuRuntime.Vendor vendor) {
        return switch (vendor) {
            case NVIDIA -> "NVIDIA";
            case AMD -> "AMD";
            case INTEL -> "Intel";
            case APPLE -> "Apple";
            case OTHER -> tr("Other GPU");
        };
    }

    @FunctionalInterface
    private interface Download {
        void run(BooleanSupplier cancelled, LongConsumer written) throws IOException;
    }

    private final class ModelTable extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private final List<BuildingModel> models = BuildingModel.supported();
        private final String[] columns = {tr("Model"), tr("Status"), tr("File Size")};

        @Override
        public int getRowCount() {
            return models.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int column) {
            return columns[column];
        }

        @Override
        public Object getValueAt(int row, int column) {
            var model = models.get(row);
            return switch (column) {
                case 0 -> model;
                case 1 -> files.isInstalled(model) ? tr("Installed") : tr("Not installed");
                case 2 -> model.fileSize >= 1_000_000_000
                        ? tr("{0} GB", Math.round(model.fileSize / 10_000_000.0) / 100.0)
                        : tr("{0} MB", Math.round(model.fileSize / 1_000_000.0));
                default -> throw new IndexOutOfBoundsException(column);
            };
        }
    }
}
