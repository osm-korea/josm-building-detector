package org.openstreetmap.josm.plugins.buildingdetector;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.table.AbstractTableModel;

import org.openstreetmap.josm.tools.Logging;

final class TuningSampleManager extends JPanel {
    private static final long serialVersionUID = 1L;
    private final transient Path directory;
    private final transient Consumer<Path> onDeleted;
    private final SampleTable entries;
    private final JTable table;
    private final JButton delete = new JButton(tr("Delete Selected Sample…"));
    private final JLabel empty = new JLabel(tr("No saved tuning samples."));

    TuningSampleManager(Path directory, Consumer<Path> onDeleted) throws IOException {
        super(new BorderLayout(0, 8));
        this.directory = directory;
        this.onDeleted = onDeleted;
        entries = new SampleTable(TuningSample.files(directory).stream().map(Row::read)
                .sorted(Comparator.comparing(Row::group).thenComparing(Row::name)).toList());
        table = new JTable(entries);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setAutoCreateRowSorter(true);
        table.setFillsViewportHeight(true);
        table.setPreferredScrollableViewportSize(new Dimension(620, 235));
        table.getColumnModel().getColumn(0).setPreferredWidth(240);
        table.getColumnModel().getColumn(1).setPreferredWidth(135);
        table.getSelectionModel().addListSelectionListener(event -> updateControls());
        add(new JScrollPane(table), BorderLayout.CENTER);

        delete.addActionListener(event -> confirmDeletion());
        var footer = new JPanel(new BorderLayout(8, 0));
        footer.add(empty, BorderLayout.CENTER);
        footer.add(delete, BorderLayout.LINE_END);
        add(footer, BorderLayout.SOUTH);
        updateControls();
    }

    private void updateControls() {
        delete.setEnabled(table.getSelectedRow() >= 0);
        empty.setVisible(entries.getRowCount() == 0);
    }

    private void confirmDeletion() {
        int selected = table.getSelectedRow();
        if (selected < 0) return;
        var row = entries.rows.get(table.convertRowIndexToModel(selected));
        var details = new Object[] {tr("Permanently delete tuning sample {0}?", row.name()), row.file().getFileName().toString()};
        var actions = new Object[] {tr("Delete"), tr("Cancel")};
        if (JOptionPane.showOptionDialog(this, details, tr("Delete Tuning Sample"), JOptionPane.DEFAULT_OPTION,
                JOptionPane.WARNING_MESSAGE, null, actions, actions[1]) != 0) return;
        try {
            deleteRow(selected);
        } catch (IOException ex) {
            Logging.error(ex);
            JOptionPane.showMessageDialog(this, tr("Could not delete tuning sample {0}. {1}", row.name(), ex.getMessage()),
                    tr("Delete Tuning Sample"), JOptionPane.ERROR_MESSAGE);
        }
    }

    void deleteRow(int viewIndex) throws IOException {
        int index = table.convertRowIndexToModel(viewIndex);
        var file = entries.rows.get(index).file();
        TuningSample.delete(directory, file);
        entries.rows.remove(index);
        entries.fireTableRowsDeleted(index, index);
        updateControls();
        onDeleted.accept(file);
    }

    private record Row(Path file, String name, String group, Integer buildings) {
        static Row read(Path file) {
            try {
                var entry = TuningSample.readEntry(file);
                if (entry == null) return new Row(file, file.getFileName().toString(), tr("Unsupported sample format"), null);
                return new Row(file, entry.name(), entry.group(), entry.buildings());
            } catch (IOException ex) {
                return new Row(file, file.getFileName().toString(), tr("Unreadable sample"), null);
            }
        }
    }

    private static final class SampleTable extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private final transient List<Row> rows;
        private final String[] columns = {tr("Sample name"), tr("Sample group"), tr("Ground-truth buildings")};

        SampleTable(List<Row> rows) {
            this.rows = new ArrayList<>(rows);
        }

        @Override
        public int getRowCount() {
            return rows.size();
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
        public Class<?> getColumnClass(int column) {
            return column == 2 ? Integer.class : String.class;
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            var row = rows.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> row.name();
                case 1 -> row.group();
                case 2 -> row.buildings();
                default -> throw new IndexOutOfBoundsException(columnIndex);
            };
        }
    }
}
