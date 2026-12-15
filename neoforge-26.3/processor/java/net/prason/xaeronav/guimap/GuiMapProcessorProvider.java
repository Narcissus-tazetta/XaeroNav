package net.prason.xaeronav.guimap;

import net.neoforged.neoforgespi.transformation.ClassProcessorProvider;

public final class GuiMapProcessorProvider implements ClassProcessorProvider {
    @Override
    public void createProcessors(Context context, Collector collector) {
        collector.add(new GuiMapProcessor());
    }
}
