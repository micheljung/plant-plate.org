[out:json][timeout:60];
area["ISO3166-1"="CH"]["admin_level"="2"]->.c;
area["boundary"="administrative"]["admin_level"="8"]["name"="Bern"]->.a;
(
  nwr["amenity"~"^(restaurant|cafe|fast_food)$"]["website"](area.a)(area.c);
  nwr["amenity"~"^(restaurant|cafe|fast_food)$"]["contact:website"](area.a)(area.c);
  nwr["amenity"~"^(restaurant|cafe|fast_food)$"]["email"](area.a)(area.c);
  nwr["amenity"~"^(restaurant|cafe|fast_food)$"]["contact:email"](area.a)(area.c);
);
out tags center;
