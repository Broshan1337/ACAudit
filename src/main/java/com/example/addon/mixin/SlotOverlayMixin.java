package com.example.addon.mixin;

import com.example.addon.modules.antidupe.SlotOverlay;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Renders the SlotOverlay module's slot ids over EVERY container screen,
 * including the player's own inventory and the creative inventory - both of
 * which override drawForeground, so we hook render() (which all of them run via
 * super.render) and draw at the GUI origin offset x+slot.x, y+slot.y.
 */
@Mixin(AbstractContainerScreen.class)
public abstract class SlotOverlayMixin {

    @Shadow protected int leftPos;
    @Shadow protected int topPos;
    @Shadow protected int imageHeight;
    @Shadow protected Slot hoveredSlot;

    @Shadow public abstract AbstractContainerMenu getMenu();

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void acaudit$drawSlotIds(GuiGraphicsExtractor context, int mouseX, int mouseY, float delta, CallbackInfo ci) {
        SlotOverlay overlay = Modules.get().get(SlotOverlay.class);
        if (overlay == null || !overlay.isActive()) return;

        Font tr = Minecraft.getInstance().font;
        int color = overlay.getColorPacked();
        boolean shadow = overlay.shadow();

        for (Slot slot : getMenu().slots) {
            context.text(tr, String.valueOf(slot.index), leftPos + slot.x, topPos + slot.y, color, shadow);
        }

        // syncId + revision above the GUI — the exact fields the dupe/manual-click modules consume.
        if (overlay.showSyncId()) {
            AbstractContainerMenu h = getMenu();
            context.text(tr, "syncId " + h.containerId + "  rev " + h.getStateId(), leftPos, topPos - 10, color, shadow);
        }

        // Hovered slot's item id + count below the GUI.
        if (overlay.showItem() && hoveredSlot != null) {
            ItemStack st = hoveredSlot.getItem();
            String line = "slot " + hoveredSlot.index + ": "
                + (st.isEmpty() ? "(empty)" : BuiltInRegistries.ITEM.getKey(st.getItem()) + " x" + st.getCount());
            context.text(tr, line, leftPos, topPos + imageHeight + 2, color, shadow);
        }
    }
}
