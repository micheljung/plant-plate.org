[out:json][timeout:60];
area["ISO3166-1"="CH"]["admin_level"="2"]->.c;
(area["boundary"="administrative"]["admin_level"="4"]["name"="Bern"];area["boundary"="administrative"]["admin_level"="4"]["name:de"="Bern"];)->.r;
area["boundary"="administrative"]["admin_level"="8"]["name"="Biel/Bienne"]->.a;
(
  nwr["amenity"~"^(restaurant|cafe|fast_food)$"]["website"](area.a)(area.r)(area.c);
  nwr["amenity"~"^(restaurant|cafe|fast_food)$"]["contact:website"](area.a)(area.r)(area.c);
  nwr["amenity"~"^(restaurant|cafe|fast_food)$"]["email"](area.a)(area.r)(area.c);
  nwr["amenity"~"^(restaurant|cafe|fast_food)$"]["contact:email"](area.a)(area.r)(area.c);
);
out tags center;
