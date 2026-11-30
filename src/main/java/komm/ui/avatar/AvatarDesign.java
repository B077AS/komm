package komm.ui.avatar;

import lombok.Getter;
import lombok.With;

import java.util.Arrays;
import java.util.List;

/** One choice of preset avatar: a symbol plus its small personalisations. */
@With
public record AvatarDesign(AvatarSymbol symbol, Palette palette, Backdrop backdrop, Tone tone) {

    /**
     * Background colour: a diagonal gradient from the top-left colour to the bottom-right one, or one of the
     * solid colours of the plain letter avatar ({@link AvatarColor}).
     */
    @Getter
    public enum Palette {
        // Both rows follow the colour wheel, from reds to pinks, with the muted colours last.
        CRIMSON("Crimson", "#7c1d30", "#da5a52"),
        EMBER("Ember", "#b8452a", "#eea04a"),
        AMBER("Amber", "#7d5c0e", "#d6ad3c"),
        MOSS("Moss", "#356b42", "#93bd62"),
        TEAL("Teal", "#17767f", "#4cc79c"),
        SKY("Sky", "#2f548c", "#62a8e0"),
        INDIGO("Indigo", "#201c46", "#5548a6"),
        LILAC("Lilac", "#b29eff", "#7c6bd0"),
        VIOLET("Violet", "#6a4fd8", "#c96aa8"),
        MAGENTA("Magenta", "#661c58", "#cc4f98"),
        ROSE("Rose", "#cc5f74", "#f1ad9c"),
        SLATE("Slate", "#363a46", "#848a9a"),
        NIGHT("Night", "#17171c", "#3c3366"),

        SOLID_RED("Solid red", "#c0392b"),
        SOLID_ORANGE("Solid orange", "#e65100"),
        SOLID_AMBER("Solid amber", "#827717"),
        SOLID_OLIVE("Solid olive", "#558b2f"),
        SOLID_GREEN("Solid green", "#2e7d32"),
        SOLID_TEAL("Solid teal", "#00695c"),
        SOLID_BLUE("Solid blue", "#1565c0"),
        SOLID_INDIGO("Solid indigo", "#4527a0"),
        SOLID_PURPLE("Solid purple", "#9580ff"),
        SOLID_PINK("Solid pink", "#c2185b"),
        SOLID_MAROON("Solid maroon", "#78281f"),
        SOLID_BROWN("Solid brown", "#5d4037");

        private final String label;
        private final String from;
        private final String to;

        Palette(String label, String solid) {
            this(label, solid, solid);
        }

        Palette(String label, String from, String to) {
            this.label = label;
            this.from = from;
            this.to = to;
        }

        public boolean isSolid() {
            return from.equals(to);
        }

        public static List<Palette> gradients() {
            return Arrays.stream(values()).filter(p -> !p.isSolid()).toList();
        }

        public static List<Palette> solids() {
            return Arrays.stream(values()).filter(Palette::isSolid).toList();
        }

        /** The solid colour the app gives this name's letter avatar when there is no picture. */
        static Palette solidFor(String name) {
            String color = AvatarColor.forName(name);
            return solids().stream().filter(p -> p.from.equals(color)).findFirst().orElse(SOLID_PURPLE);
        }
    }

    /** Faint pattern between the gradient and the symbol. */
    @Getter
    public enum Backdrop {
        NONE("None"), SHEEN("Sheen"), RINGS("Rings"), SPLIT("Split"),
        STRIPES("Stripes"), HORIZON("Horizon");

        private final String label;

        Backdrop(String label) {
            this.label = label;
        }
    }

    /** Colour of the symbol. */
    @Getter
    public enum Tone {
        WHITE("White", "#ffffff"), LILAC("Lilac", "#e5dfff"), INK("Ink", "#141318");

        private final String label;
        private final String color;

        Tone(String label, String color) {
            this.label = label;
            this.color = color;
        }
    }

    public static AvatarDesign of(AvatarSymbol symbol, Palette palette) {
        return new AvatarDesign(symbol, palette, Backdrop.NONE, Tone.WHITE);
    }

    /** What a new server starts with, and what the picker opens on. */
    public static AvatarDesign standard() {
        return of(AvatarSymbol.KOMM, Palette.LILAC);
    }

    /** The plain letter avatar: first letter, white, on the solid colour that belongs to the name. */
    public static AvatarDesign letter(String name) {
        return new AvatarDesign(AvatarSymbol.MONOGRAM, Palette.solidFor(name), Backdrop.NONE, Tone.WHITE);
    }

    public String describe() {
        return symbol.getLabel() + " · " + palette.getLabel();
    }
}
