package net.slavus.spaas.adopt;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvFile;

/**
 * Plan usklađivanja preuzetog servisa.
 *
 * @param newCompose compose upravljanog servisa nakon usklađivanja (bez objavljenih portova; na ne-edge nodeu samo
 *     objava {@code <wgIp>:<hostPort>:<port>} izloženog kontejnera)
 * @param volumeMoves {@code vol:<ime> -> _data/<dir>} ili {@code bind:<izvor> -> _data/<dir>}; bind mount
 *     datoteke ima oblik {@code bind:<izvor> -> _data/<dir>/<datoteka>}
 * @param originalPorts {@code ports} izloženog kontejnera prije usklađivanja (kratka sintaksa); ostaju objavljeni
 *     dok je servis u stanju {@code converting}
 * @param domain domena rute u Caddyju (null: servis bez rute)
 * @param expose izloženi kontejner i port (null kad nema domene ni izabranog kontejnera)
 * @param env .env upravljanog servisa: izvorni .env uz varijable iz {@code environment} blokova (nikad se ne
 *     vraća kroz API)
 * @param inPlace izvorni direktorij je ujedno direktorij servisa ({@code <basePath>/<svc>}): podaci pod
 *     {@code _data/} ostaju na mjestu, a upravljane datoteke se pišu u isti direktorij (povratak ga vraća iz
 *     {@code source.tgz})
 * @param upstreamRenames staro → novo ime kontejnera za upstreamove u ručnom dijelu Caddyfilea
 * @param hostPort host port objave na wg IP-u ne-edge noda (null na edge nodeu i za servis bez domene)
 */
public record ConversionPlan(
        String service,
        byte[] newCompose,
        List<String> volumeMoves,
        List<String> originalPorts,
        String domain,
        List<String> notes,
        ServiceSpec.Expose expose,
        EnvFile env,
        boolean inPlace,
        Map<String, String> upstreamRenames,
        Integer hostPort) {}
