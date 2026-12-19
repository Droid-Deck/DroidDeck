param([string]$Path, [string]$Phrase)
# How bright one labelled row of a menu is.
#
# The pause list carries its cursor somewhere it remembers between sessions, so a
# blind "right then A" can land on the neighbouring tile -- it did, and opened the
# Star Card panel on a screen with no join on it. What distinguishes the row the
# cursor is on is not text: it is the highlight drawn behind it. So this reports the
# mean brightness of the rectangle around a given label, which the driver compares
# before and after a press to know the cursor arrived before it commits to A.
#
# OCR comes from the existing helper so there is one OCR implementation, and the
# same retry behaviour applies. System.Drawing reads the pixels because the file
# being measured is already staged on a native Windows path.

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$boxes = & (Join-Path $here 'fh4-ocr.ps1') -Path $Path -Boxes

$pattern = '^\s*(\d+),\s*(\d+)\s+(\d+)x(\d+)\s+\|\s*(.*)$'
$want = $Phrase.ToUpperInvariant()
$hit = $null
foreach ($line in $boxes) {
    $m = [regex]::Match($line, $pattern)
    if (-not $m.Success) { continue }
    $text = $m.Groups[5].Value.ToUpperInvariant()
    if ($text.Contains($want)) {
        $hit = @{
            X = [int]$m.Groups[1].Value
            Y = [int]$m.Groups[2].Value
            W = [int]$m.Groups[3].Value
            H = [int]$m.Groups[4].Value
            Text = $m.Groups[5].Value
        }
        break
    }
}
if (-not $hit) { Write-Output "NOT_FOUND $Phrase"; exit 3 }

Add-Type -AssemblyName System.Drawing
$bmp = [System.Drawing.Bitmap]::FromFile((Resolve-Path -LiteralPath $Path).Path)
try {
    # Pad around the glyphs: the highlight is a filled bar wider than the text.
    $x0 = [Math]::Max(0, $hit.X - $hit.W)
    $y0 = [Math]::Max(0, $hit.Y - [int]($hit.H / 2))
    $x1 = [Math]::Min($bmp.Width - 1, $hit.X + $hit.W)
    $y1 = [Math]::Min($bmp.Height - 1, $hit.Y + [int]($hit.H * 1.5))
    $sum = 0.0; $n = 0
    # Every second pixel: enough to separate a highlight from a dark row, and a
    # quarter of the reads on a 2688-wide screenshot.
    for ($y = $y0; $y -le $y1; $y += 2) {
        for ($x = $x0; $x -le $x1; $x += 2) {
            $c = $bmp.GetPixel($x, $y)
            $sum += 0.2126 * $c.R + 0.7152 * $c.G + 0.0722 * $c.B
            $n++
        }
    }
    if ($n -eq 0) { Write-Output "NOT_FOUND $Phrase"; exit 3 }
    "{0} luma={1:F1} box={2},{3} {4}x{5}" -f $hit.Text, ($sum / $n), $hit.X, $hit.Y, $hit.W, $hit.H
}
finally { $bmp.Dispose() }
