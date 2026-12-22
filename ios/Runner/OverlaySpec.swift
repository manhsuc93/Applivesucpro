import UIKit
import CoreGraphics

/// Thông số overlay (khớp JSON do Flutter gửi xuống).
struct OverlaySpec {
    var scoreVisible = false
    var teamA = "HOME"
    var teamB = "AWAY"
    var scoreA = 0
    var scoreB = 0
    var scoreX: CGFloat = 0.5
    var scoreY: CGFloat = 0.1
    var scoreScale: CGFloat = 1

    var marqueeVisible = false
    var marqueeText = ""
    var marqueeSpeed: CGFloat = 120
    var marqueeY: CGFloat = 0.9
    var marqueeScale: CGFloat = 1

    var logoVisible = false
    var logoPath: String?
    var logoX: CGFloat = 0.14
    var logoY: CGFloat = 0.12
    var logoScale: CGFloat = 1

    var imageVisible = false
    var imagePath: String?
    var imageX: CGFloat = 0.5
    var imageY: CGFloat = 0.5
    var imageScale: CGFloat = 1

    var videoVisible = false
    var videoPath: String?
    var ingestPort = 1935

    private var marqueeOffset: CGFloat = 0

    var hasContent: Bool { scoreVisible || marqueeVisible || logoVisible || imageVisible }

    init() {}

    init(json: String) {
        guard let data = json.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        scoreVisible = obj["scoreVisible"] as? Bool ?? false
        teamA = obj["teamA"] as? String ?? "HOME"
        teamB = obj["teamB"] as? String ?? "AWAY"
        scoreA = obj["scoreA"] as? Int ?? 0
        scoreB = obj["scoreB"] as? Int ?? 0
        scoreX = CGFloat(obj["scoreX"] as? Double ?? 0.5)
        scoreY = CGFloat(obj["scoreY"] as? Double ?? 0.1)
        scoreScale = CGFloat(obj["scoreScale"] as? Double ?? 1)
        marqueeVisible = obj["marqueeVisible"] as? Bool ?? false
        marqueeText = obj["marqueeText"] as? String ?? ""
        marqueeSpeed = CGFloat(obj["marqueeSpeed"] as? Double ?? 120)
        marqueeY = CGFloat(obj["marqueeY"] as? Double ?? 0.9)
        marqueeScale = CGFloat(obj["marqueeScale"] as? Double ?? 1)
        logoVisible = obj["logoVisible"] as? Bool ?? false
        logoPath = obj["logoPath"] as? String
        logoX = CGFloat(obj["logoX"] as? Double ?? 0.14)
        logoY = CGFloat(obj["logoY"] as? Double ?? 0.12)
        logoScale = CGFloat(obj["logoScale"] as? Double ?? 1)
        imageVisible = obj["imageVisible"] as? Bool ?? false
        imagePath = obj["imagePath"] as? String
        imageX = CGFloat(obj["imageX"] as? Double ?? 0.5)
        imageY = CGFloat(obj["imageY"] as? Double ?? 0.5)
        imageScale = CGFloat(obj["imageScale"] as? Double ?? 1)
        videoVisible = obj["videoVisible"] as? Bool ?? false
        videoPath = obj["videoPath"] as? String
        ingestPort = obj["rtmpInPort"] as? Int ?? 1935
    }

    mutating func advanceMarquee(_ dt: CGFloat) {
        marqueeOffset -= marqueeSpeed * dt
    }

    func draw(in ctx: CGContext, width: CGFloat, height: CGFloat) {
        guard hasContent else { return }
        UIGraphicsPushContext(ctx)
        ctx.saveGState()
        ctx.translateBy(x: 0, y: height)
        ctx.scaleBy(x: 1, y: -1)

        if logoVisible, let path = logoPath, let img = UIImage(contentsOfFile: path) {
            drawImage(img, x: logoX, y: logoY, scale: logoScale, maxFrac: 0.22, width: width, height: height, ctx: ctx)
        }
        if imageVisible, let path = imagePath, let img = UIImage(contentsOfFile: path) {
            drawImage(img, x: imageX, y: imageY, scale: imageScale, maxFrac: 0.6, width: width, height: height, ctx: ctx)
        }
        if scoreVisible { drawScore(ctx: ctx, width: width, height: height) }
        if marqueeVisible { drawMarquee(ctx: ctx, width: width, height: height) }

        ctx.restoreGState()
        UIGraphicsPopContext()
    }

    private func drawScore(ctx: CGContext, width: CGFloat, height: CGFloat) {
        let panelW = width * 0.62 * scoreScale
        let panelH = height * 0.085 * scoreScale
        let cx = scoreX * width
        let cy = scoreY * height
        let rect = CGRect(x: cx - panelW / 2, y: cy - panelH / 2, width: panelW, height: panelH)

        ctx.setFillColor(UIColor(red: 0.05, green: 0.06, blue: 0.09, alpha: 0.85).cgColor)
        let path = UIBezierPath(roundedRect: rect, cornerRadius: panelH * 0.28)
        ctx.addPath(path.cgPath)
        ctx.fillPath()

        ctx.setFillColor(UIColor(red: 0.9, green: 0.22, blue: 0.21, alpha: 1).cgColor)
        let bar = CGRect(x: rect.minX, y: rect.minY, width: panelW * 0.06, height: panelH)
        ctx.addPath(UIBezierPath(roundedRect: bar, cornerRadius: panelH * 0.2).cgPath)
        ctx.fillPath()

        let scoreFont = UIFont.systemFont(ofSize: panelH * 0.55, weight: .bold)
        let scoreText = "\(scoreA) : \(scoreB)"
        let scoreAttr: [NSAttributedString.Key: Any] = [
            .font: scoreFont,
            .foregroundColor: UIColor.white
        ]
        let scoreSize = (scoreText as NSString).size(withAttributes: scoreAttr)
        (scoreText as NSString).draw(at: CGPoint(x: rect.midX - scoreSize.width / 2,
                                                 y: rect.midY - scoreSize.height / 2),
                                     withAttributes: scoreAttr)

        let nameFont = UIFont.systemFont(ofSize: panelH * 0.28, weight: .semibold)
        let nameAttr: [NSAttributedString.Key: Any] = [
            .font: nameFont,
            .foregroundColor: UIColor(white: 1, alpha: 0.9)
        ]
        (String(teamA.prefix(10)) as NSString).draw(
            at: CGPoint(x: rect.minX + panelW * 0.09, y: rect.midY - panelH * 0.14),
            withAttributes: nameAttr)
        let bText = String(teamB.prefix(10)) as NSString
        let bSize = bText.size(withAttributes: nameAttr)
        bText.draw(at: CGPoint(x: rect.maxX - bSize.width - panelW * 0.03, y: rect.midY - panelH * 0.14),
                   withAttributes: nameAttr)
    }

    private func drawMarquee(ctx: CGContext, width: CGFloat, height: CGFloat) {
        guard !marqueeText.isEmpty else { return }
        let fontSize = height * 0.045 * marqueeScale
        let attr: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: fontSize, weight: .bold),
            .foregroundColor: UIColor.white
        ]
        let text = marqueeText as NSString
        let textWidth = text.size(withAttributes: attr).width
        let bandH = fontSize * 1.9
        let y = marqueeY * height
        let top = min(max(y - bandH / 2, 0), height - bandH)

        ctx.setFillColor(UIColor(white: 0, alpha: 0.6).cgColor)
        ctx.fill(CGRect(x: 0, y: top, width: width, height: bandH))

        if marqueeOffset < -textWidth { marqueeOffset = width }

        text.draw(at: CGPoint(x: marqueeOffset, y: top + bandH * 0.25), withAttributes: attr)
        if marqueeOffset + textWidth < width {
            text.draw(at: CGPoint(x: marqueeOffset + textWidth + width * 0.08, y: top + bandH * 0.25),
                      withAttributes: attr)
        }
    }

    private func drawImage(_ img: UIImage, x: CGFloat, y: CGFloat, scale: CGFloat, maxFrac: CGFloat,
                           width: CGFloat, height: CGFloat, ctx: CGContext) {
        var w = width * maxFrac * scale
        var h = w * img.size.height / max(img.size.width, 1)
        let maxH = height * maxFrac * scale
        if h > maxH { h = maxH; w = h * img.size.width / max(img.size.height, 1) }
        let rect = CGRect(x: x * width - w / 2, y: y * height - h / 2, width: w, height: h)
        img.draw(in: rect)
    }
}
