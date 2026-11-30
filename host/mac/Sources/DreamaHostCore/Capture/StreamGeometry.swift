/// Stream size maths: the display scaled into `maxWidth × maxHeight` keeping its aspect ratio,
/// even dimensions, never larger than the display, no black bars.
public enum StreamGeometry {
    public static func fit(displayWidth: Int, displayHeight: Int, maxWidth: Int, maxHeight: Int) -> (width: Int, height: Int) {
        guard displayWidth > 0, displayHeight > 0 else {
            return (evenFloor(max(2, maxWidth)), evenFloor(max(2, maxHeight)))
        }
        let mw = maxWidth > 0 ? maxWidth : displayWidth
        let mh = maxHeight > 0 ? maxHeight : displayHeight
        let scale = min(1.0, min(Double(mw) / Double(displayWidth), Double(mh) / Double(displayHeight)))
        let w = evenFloor(Int((Double(displayWidth) * scale).rounded()))
        let h = evenFloor(Int((Double(displayHeight) * scale).rounded()))
        return (max(2, min(w, evenFloor(mw))), max(2, min(h, evenFloor(mh))))
    }

    static func evenFloor(_ v: Int) -> Int { v & ~1 }
}
