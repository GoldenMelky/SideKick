//! ProductType -> friendly marketing name.
//!
//! Small static table covering the identifiers corroborated by public device
//! code lists (theiphonewiki/adamawolf gist, Apple developer forums). Anything
//! not listed falls back to the raw ProductType string — a real value, never
//! a guess. Kept deliberately conservative: a wrong name is worse than a raw
//! identifier.

/// Maps a lockdown `ProductType` (e.g. `iPad14,8`) to a friendly name.
/// Falls back to the input unchanged when unknown.
pub fn friendly_name(product_type: &str) -> String {
    let name: &str = match product_type {
        // ---- iPhone ----
        "iPhone6,1" | "iPhone6,2" => "iPhone 5s",
        "iPhone7,1" => "iPhone 6 Plus",
        "iPhone7,2" => "iPhone 6",
        "iPhone8,1" => "iPhone 6s",
        "iPhone8,4" => "iPhone SE (1st generation)",
        "iPhone9,1" | "iPhone9,3" => "iPhone 7",
        "iPhone9,2" | "iPhone9,4" => "iPhone 7 Plus",
        "iPhone10,1" | "iPhone10,4" => "iPhone 8",
        "iPhone10,2" | "iPhone10,5" => "iPhone 8 Plus",
        "iPhone10,3" | "iPhone10,6" => "iPhone X",
        "iPhone11,2" => "iPhone XS",
        "iPhone11,4" | "iPhone11,6" => "iPhone XS Max",
        "iPhone11,8" => "iPhone XR",
        "iPhone12,1" => "iPhone 11",
        "iPhone12,3" => "iPhone 11 Pro",
        "iPhone12,5" => "iPhone 11 Pro Max",
        "iPhone12,8" => "iPhone SE (2nd generation)",
        "iPhone13,1" => "iPhone 12 mini",
        "iPhone13,2" => "iPhone 12",
        "iPhone13,3" => "iPhone 12 Pro",
        "iPhone13,4" => "iPhone 12 Pro Max",
        "iPhone14,2" => "iPhone 13 Pro",
        "iPhone14,3" => "iPhone 13 Pro Max",
        "iPhone14,4" => "iPhone 13 mini",
        "iPhone14,5" => "iPhone 13",
        "iPhone14,6" => "iPhone SE (3rd generation)",
        "iPhone14,7" => "iPhone 14",
        "iPhone14,8" => "iPhone 14 Plus",
        "iPhone15,2" => "iPhone 14 Pro",
        "iPhone15,3" => "iPhone 14 Pro Max",
        "iPhone15,4" => "iPhone 15",
        "iPhone15,5" => "iPhone 15 Plus",
        "iPhone16,1" => "iPhone 15 Pro",
        "iPhone16,2" => "iPhone 15 Pro Max",
        "iPhone17,1" => "iPhone 16 Pro",
        "iPhone17,2" => "iPhone 16 Pro Max",
        "iPhone17,3" => "iPhone 16",
        "iPhone17,4" => "iPhone 16 Plus",
        "iPhone17,5" => "iPhone 16e",
        "iPhone18,1" => "iPhone 17 Pro",
        "iPhone18,2" => "iPhone 17 Pro Max",
        "iPhone18,3" => "iPhone 17",
        "iPhone18,4" => "iPhone Air",

        // ---- iPad ----
        "iPad1,1" => "iPad",
        "iPad2,5" | "iPad2,6" | "iPad2,7" => "iPad mini",
        "iPad4,4" | "iPad4,5" | "iPad4,6" => "iPad mini 2",
        "iPad4,7" | "iPad4,8" | "iPad4,9" => "iPad mini 3",
        "iPad6,7" | "iPad6,8" => "iPad Pro 12.9-inch",
        "iPad7,1" | "iPad7,2" => "iPad Pro 12.9-inch (2nd generation)",
        "iPad8,1" | "iPad8,2" => "iPad Pro 11-inch",
        "iPad8,5" | "iPad8,6" | "iPad8,7" | "iPad8,8" => "iPad Pro 12.9-inch (3rd generation)",
        "iPad8,9" | "iPad8,10" => "iPad Pro 11-inch (2nd generation)",
        "iPad8,11" | "iPad8,12" => "iPad Pro 12.9-inch (4th generation)",
        "iPad11,1" | "iPad11,2" => "iPad mini (5th generation)",
        "iPad11,3" | "iPad11,4" => "iPad Air (3rd generation)",
        "iPad12,1" => "iPad (9th generation)",
        "iPad13,1" | "iPad13,2" => "iPad Air (4th generation)",
        "iPad13,8" | "iPad13,9" | "iPad13,10" | "iPad13,11" => "iPad Pro 12.9-inch (5th generation)",
        "iPad13,16" | "iPad13,17" => "iPad Air (5th generation)",
        "iPad13,18" | "iPad13,19" => "iPad (10th generation)",
        "iPad14,1" => "iPad mini (6th generation)",
        "iPad14,3" | "iPad14,4" => "iPad Pro 11-inch (M4)",
        "iPad14,5" | "iPad14,6" => "iPad Pro 12.9-inch (M2)",
        "iPad14,8" | "iPad14,9" => "iPad Air 11-inch (M2)",
        "iPad14,10" | "iPad14,11" => "iPad Air 13-inch (M2)",
        "iPad15,3" | "iPad15,4" => "iPad Air 11-inch (M3)",
        "iPad15,5" | "iPad15,6" => "iPad Air 13-inch (M3)",
        "iPad15,7" | "iPad15,8" => "iPad (A16)",
        "iPad16,1" | "iPad16,2" => "iPad mini (A17 Pro)",
        "iPad16,3" | "iPad16,4" => "iPad Pro 11-inch (M4)",
        "iPad16,5" | "iPad16,6" => "iPad Pro 13-inch (M4)",
        "iPad16,8" | "iPad16,9" => "iPad Air 11-inch (M4)",
        "iPad16,10" | "iPad16,11" => "iPad Air 13-inch (M4)",
        "iPad17,1" | "iPad17,2" => "iPad Pro 11-inch (M5)",
        "iPad17,3" | "iPad17,4" => "iPad Pro 13-inch (M5)",

        // ---- Unknown: fall back to the raw ProductType (real value). ----
        other => other,
    };
    name.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn known_models_map_to_friendly_names() {
        assert_eq!(friendly_name("iPhone16,1"), "iPhone 15 Pro");
        assert_eq!(friendly_name("iPad14,8"), "iPad Air 11-inch (M2)");
        assert_eq!(friendly_name("iPad14,1"), "iPad mini (6th generation)");
        assert_eq!(friendly_name("iPhone18,4"), "iPhone Air");
    }

    #[test]
    fn unknown_product_type_falls_back_to_raw() {
        assert_eq!(friendly_name("iPhone99,9"), "iPhone99,9");
        assert_eq!(friendly_name(""), "");
    }
}