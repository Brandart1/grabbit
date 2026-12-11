import 'package:flutter/material.dart';

const carrot = Color(0xFFED7B1C);

ThemeData buildTheme(Brightness b) => ThemeData(
      useMaterial3: true,
      colorScheme: ColorScheme.fromSeed(seedColor: carrot, brightness: b),
    );
