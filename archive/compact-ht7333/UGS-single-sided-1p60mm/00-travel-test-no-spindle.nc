(Travel check, spindle off; same XY limits as the 4 mm profile)
(GRBL 1.1; mm; G54; copper side up)
(X0 Y0 lower-left finished board; Z0 copper surface)
G21 G90 G17 G94 G54
G40 G49 G80
M5
G0 Z5.000
G0 X-2.000 Y-2.000
G0 X32.500 Y-2.000
G0 X32.500 Y40.000
G0 X-2.000 Y40.000
G0 X-2.000 Y-2.000
G0 X0.000 Y0.000
G0 Z5.000
M5
M30
