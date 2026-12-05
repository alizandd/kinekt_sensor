# OLD placeholder art (superseded by make_logo.py, which builds banner/icon from the Miloo logo).
Add-Type -AssemblyName System.Drawing
$res = Join-Path $PSScriptRoot "..\res\drawable"
New-Item -ItemType Directory -Force $res | Out-Null

function Draw-Cat($g, [float]$x, [float]$y, [float]$k) {
    $fur = [System.Drawing.Color]::FromArgb(228, 166, 126)
    $line = New-Object System.Drawing.Pen ([System.Drawing.Color]::FromArgb(168, 106, 80)), (2 * $k / 2)
    $furB = New-Object System.Drawing.SolidBrush $fur
    foreach ($s in @(-1, 1)) {
        $pts = [System.Drawing.PointF[]]@(
            (New-Object System.Drawing.PointF ($x + $s * 15 * $k), ($y - 7 * $k)),
            (New-Object System.Drawing.PointF ($x + $s * 15 * $k), ($y - 28 * $k)),
            (New-Object System.Drawing.PointF ($x + $s * 1 * $k), ($y - 15 * $k)))
        $g.FillPolygon($furB, $pts); $g.DrawPolygon($line, $pts)
    }
    $g.FillEllipse($furB, $x - 20 * $k, $y - 15 * $k, 40 * $k, 33 * $k)
    $g.DrawEllipse($line, $x - 20 * $k, $y - 15 * $k, 40 * $k, 33 * $k)
    $eye = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(33, 51, 65))
    $g.FillEllipse($eye, $x - 9.5 * $k, $y - 5.5 * $k, 5 * $k, 5 * $k)
    $g.FillEllipse($eye, $x + 4.5 * $k, $y - 5.5 * $k, 5 * $k, 5 * $k)
    $nose = [System.Drawing.PointF[]]@(
        (New-Object System.Drawing.PointF ($x - 3 * $k), ($y + 3 * $k)),
        (New-Object System.Drawing.PointF ($x + 3 * $k), ($y + 3 * $k)),
        (New-Object System.Drawing.PointF $x, ($y + 7 * $k)))
    $g.FillPolygon((New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(145, 80, 75))), $nose)
}

function New-Canvas($w, $h) {
    $bmp = New-Object System.Drawing.Bitmap $w, $h
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = 'AntiAlias'; $g.TextRenderingHint = 'AntiAliasGridFit'
    $rect = New-Object System.Drawing.Rectangle 0, 0, $w, $h
    $grad = New-Object System.Drawing.Drawing2D.LinearGradientBrush $rect, ([System.Drawing.Color]::FromArgb(22, 44, 68)), ([System.Drawing.Color]::FromArgb(9, 17, 27)), 90
    $g.FillRectangle($grad, $rect)
    return @($bmp, $g)
}

# Banner 320x180
$bmp, $g = New-Canvas 320 180
Draw-Cat $g 70 98 2.2
$star = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 220, 100))
$g.FillEllipse($star, 268, 22, 30, 30)
$g.DrawString("MILO", (New-Object System.Drawing.Font "Segoe UI", 34, ([System.Drawing.FontStyle]::Bold)), [System.Drawing.Brushes]::White, 130, 52)
$g.DrawString("motion", (New-Object System.Drawing.Font "Segoe UI", 15), (New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(244, 201, 93))), 134, 108)
$bmp.Save((Join-Path $res "banner.png"), [System.Drawing.Imaging.ImageFormat]::Png); $g.Dispose(); $bmp.Dispose()

# Icon 192x192
$bmp, $g = New-Canvas 192 192
Draw-Cat $g 96 104 3.6
$bmp.Save((Join-Path $res "icon.png"), [System.Drawing.Imaging.ImageFormat]::Png); $g.Dispose(); $bmp.Dispose()
Write-Host "images written to $res"
