package org.openstreetmap.josm.plugins.buildingdetector;

import java.awt.image.BufferedImage;
import java.awt.AlphaComposite;
import java.util.List;

import org.openstreetmap.josm.gui.MapView;
import org.openstreetmap.josm.gui.MapViewState;
import org.openstreetmap.josm.gui.layer.AbstractTileSourceLayer;
import org.openstreetmap.josm.data.imagery.ImageryInfo;
import org.openstreetmap.josm.gui.layer.ImageryLayer;
import org.openstreetmap.josm.gui.layer.Layer;
import org.openstreetmap.josm.gui.layer.imagery.MVTLayer;

record ImagerySnapshot(BufferedImage image, MapViewState state, String source) {
    double metresPerPixel() {
        return metresPerPixel(state, image.getWidth(), image.getHeight());
    }

    static double metresPerPixel(MapViewState state, int width, int height) {
        double x = width / 2.0;
        double y = height / 2.0;
        var center = state.getForView(x, y).getLatLon();
        double horizontal = center.greatCircleDistance(state.getForView(x + 1, y).getLatLon());
        double vertical = center.greatCircleDistance(state.getForView(x, y + 1).getLatLon());
        return Math.sqrt(horizontal * vertical);
    }

    static ImageryLayer topImagery(List<Layer> stack) {
        for (int i = stack.size() - 1; i >= 0; i--) {
            if (stack.get(i) instanceof ImageryLayer imagery && !(imagery instanceof MVTLayer)
                    && imagery.isVisible() && imagery.getOpacity() > 0) {
                return imagery;
            }
        }
        return null;
    }

    static ImagerySnapshot capture(MapView view, AbstractTileSourceLayer<?> imagery) {
        int width = view.getWidth();
        int height = view.getHeight();
        var state = view.getState();
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        var graphics = image.createGraphics();
        var settings = imagery.getDisplaySettings();
        boolean autoload = settings.isAutoLoad();
        boolean borders = settings.isShowTileBorders();
        boolean errors = settings.isShowErrors();
        try {
            if (autoload) settings.setAutoLoad(false);
            if (borders) settings.setShowTileBorders(false);
            if (errors) settings.setShowErrors(false);
            graphics.setClip(0, 0, width, height);
            view.paintLayer(imagery, graphics);
            var info = imagery.getInfo();
            if (info.requiresAttribution() || info.getImageryType() == ImageryInfo.ImageryType.BING) {
                graphics.setComposite(AlphaComposite.Clear);
                int footer = Math.min(32, height / 4);
                graphics.fillRect(0, height - footer, width, footer);
            }
        } finally {
            graphics.dispose();
            if (errors) settings.setShowErrors(true);
            if (borders) settings.setShowTileBorders(true);
            if (autoload) settings.setAutoLoad(true);
        }
        return new ImagerySnapshot(image, state, imagery.getName());
    }
}
