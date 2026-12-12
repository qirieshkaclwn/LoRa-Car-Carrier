(Test on a separate scrap piece. Set its XY0 and copper Z0 before loading.)
(V bit 20 deg, nominal tip 0.10. 10 mm test groove at Z-0.080.)
G21 G90 G17 G94 G54
G40 G49 G80
M5
G0 Z5.000
M3 S10000
G4 P2
G0 X2.000 Y2.000
G1 Z-0.080 F30
G1 X12.000 Y2.000 F100
G0 Z5.000
M5
M30
