import 'package:flutter/material.dart';

/// The app's rabbit logo (assets/logo/grabbit.svg, rendered to PNG), as a
/// small rounded app icon.
class GrabbitLogo extends StatelessWidget {
  const GrabbitLogo({super.key, this.size = 28});

  final double size;

  @override
  Widget build(BuildContext context) => ClipRRect(
        borderRadius: BorderRadius.circular(size * 0.25),
        child: Image.asset(
          'assets/logo/app-icon-192.png',
          width: size,
          height: size,
          filterQuality: FilterQuality.medium,
          semanticLabel: 'Grabbit logo',
        ),
      );
}
