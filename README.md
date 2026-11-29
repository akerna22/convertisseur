# Pdf2Idml : convertir un PDF en IDML (InDesign) avec Java seul

`Pdf2Idml.java` est un fichier unique, en Java pur : aucune bibliothèque à télécharger, aucune compilation à faire.
Il lit un PDF et produit un fichier `.idml` que tu ouvres dans InDesign, avec une mise en page proche de l'original et un texte modifiable.

Chaîne complète pour tes HTML :

```
mon_fichier.html  ->  mon_fichier.pdf  ->  mon_fichier.idml
   (ton générateur)     (impression PDF)     (Pdf2Idml.java)
```

---

## 1. Prérequis : un JDK (version 11 ou plus)

Il faut un **JDK**, pas seulement un JRE : le lancement direct d'un `.java` a besoin du compilateur intégré.

**Vérifier si tu l'as déjà** (ouvre un terminal) :

```
java -version
```

Si tu vois `openjdk version "17..."` ou `"21..."` (11 ou plus), passe à l'étape 2.
Sinon, installe-en un :

| Système | Commande d'installation | Ou téléchargement direct |
|---|---|---|
| Windows | `winget install EclipseAdoptium.Temurin.21.JDK` | https://adoptium.net/temurin/releases/?version=21&os=windows |
| macOS | `brew install --cask temurin@21` | https://adoptium.net/temurin/releases/?version=21&os=mac |
| Linux (Debian/Ubuntu) | `sudo apt install openjdk-21-jdk` | https://adoptium.net/temurin/releases/?version=21&os=linux |

Après l'installation, **ferme puis rouvre ton terminal**, et relance `java -version` pour confirmer.

---

## 2. Préparer le dossier de travail

1. Crée un dossier, par exemple `C:\idml` (Windows) ou `~/idml` (macOS/Linux).
2. Copie dedans :
   - `Pdf2Idml.java`
   - le ou les PDF à convertir.
3. Ouvre un terminal **dans ce dossier** :
   - Windows : dans l'Explorateur, tape `cmd` dans la barre d'adresse du dossier puis Entrée. Autre solution : `cd C:\idml`.
   - macOS/Linux : `cd ~/idml`.

---

## 3. Convertir un PDF

```
java Pdf2Idml.java mon_fichier.pdf
```

Résultat dans le même dossier :

- `mon_fichier.idml` : le fichier InDesign.
- `mon_fichier_Links/` : les images extraites. **À garder à côté du .idml.**

Le programme affiche le nombre de pages, de blocs de texte, de formes et d'images, la liste des polices utilisées, et d'éventuels avertissements.

### Choisir le nom de sortie

```
java Pdf2Idml.java mon_fichier.pdf resultat/mon_fichier.idml
```

### Mode `--exact` : garder les retours à la ligne du PDF

Par défaut, les lignes sont regroupées en paragraphes qui se reflowent (plus pratique pour modifier le texte).
Avec `--exact`, chaque ligne du PDF garde son retour à la ligne forcé : la mise en page est figée au plus près de l'original.

```
java Pdf2Idml.java mon_fichier.pdf --exact
```

### Convertir tous les PDF d'un dossier

Windows (cmd) :

```
for %f in (*.pdf) do java Pdf2Idml.java "%f"
```

Windows (PowerShell) :

```
Get-ChildItem *.pdf | ForEach-Object { java Pdf2Idml.java $_.Name }
```

macOS / Linux :

```
for f in *.pdf; do java Pdf2Idml.java "$f"; done
```

### Variante : compiler une fois, lancer plus vite

```
javac Pdf2Idml.java
java Pdf2Idml mon_fichier.pdf
```

---

## 4. Ouvrir le résultat dans InDesign

1. InDesign : **Fichier > Ouvrir**, choisis le `.idml`.
2. Si une alerte signale des **polices manquantes** : **Texte > Rechercher une police**, puis remplace-les (voir l'étape 6).
3. Si les images sont signalées manquantes : **Fenêtre > Liens**, puis **Relier à...** vers le dossier `_Links`.
4. Enregistre en `.indd` : **Fichier > Enregistrer sous**.

---

## 5. Générer le PDF depuis ton HTML (rappel)

Pour de bons résultats, le PDF doit contenir du **vrai texte** (pas de texte converti en tracés ni en image) avec des polices intégrées.

**Depuis Chrome ou Edge (manuel)** : Ctrl+P, destination « Enregistrer au format PDF », marges « Aucune », cocher « Graphiques d'arrière-plan ».

**Depuis le terminal avec Chrome (automatique)** :

Windows :

```
"C:\Program Files\Google\Chrome\Application\chrome.exe" --headless --print-to-pdf="mon_fichier.pdf" --no-pdf-header-footer "file:///C:/idml/mon_fichier.html"
```

macOS :

```
"/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" --headless --print-to-pdf="mon_fichier.pdf" --no-pdf-header-footer "file:///Users/toi/idml/mon_fichier.html"
```

Linux :

```
google-chrome --headless --print-to-pdf="mon_fichier.pdf" --no-pdf-header-footer "file:///home/toi/idml/mon_fichier.html"
```

Adapte les chemins à ton installation. Dans ton code HTML, évite ce qui n'est pas repris par la conversion : dégradés, ombres, `transform: rotate`, opacité, masques.

---

## 6. Corriger les polices (optionnel)

Le programme déduit les noms de police du PDF (par exemple `Arial-BoldMT` devient `Arial` / `Bold`).
Pour forcer une correspondance, crée un fichier `fontmap.properties` **dans le dossier d'où tu lances la commande** :

```
Arial-BoldMT = Arial|Bold
Calibri-Light = Calibri|Light
Montserrat-SemiBold = Montserrat|SemiBold
```

Format : `NomPolicePDF = Famille|Style`. Le nom PDF est celui affiché dans la liste « Polices utilisées » au lancement (sans le préfixe de sous-ensemble type `ABCDEF+`).
Relance ensuite la conversion.

---

## 7. Ce qui est converti, et ce qui ne l'est pas

**Converti**
- Texte : police, corps, interlignage, couleur, justification, alignement centré ou à droite, accents.
- Formes : rectangles, traits, courbes, avec fond et contour.
- Images : JPEG repris tels quels, autres images converties en PNG, transparence comprise.
- Plusieurs pages, avec leur taille propre.

**Non pris en charge**
- PDF protégé par mot de passe (enlève d'abord la protection).
- PDF scanné (une image sans texte) : rien à convertir.
- Texte pivoté : placé sans rotation (avertissement affiché).
- Dégradés, ombres, opacité, masques de détourage, images en ligne.
- Rotation de page (`/Rotate`) : ignorée.

---

## 8. Dépannage

| Symptôme | Cause probable | Solution |
|---|---|---|
| `java : commande introuvable` | Java non installé ou terminal pas rouvert | Étape 1, puis rouvrir le terminal |
| `error: ... no compiler` ou erreur de lancement du `.java` | JRE sans JDK | Installer un JDK (étape 1) |
| `Erreur : PDF chiffré/protégé` | PDF protégé | Retirer la protection puis relancer |
| Texte avec des `?` ou des caractères bizarres | Police sans table Unicode dans le PDF | Régénérer le PDF avec des polices intégrées standard |
| Un bloc de texte est coupé ou mal regroupé | Regroupement automatique approximatif | Essayer `--exact` |
| InDesign refuse d'ouvrir le `.idml` | Structure IDML à corriger | Envoyer le message d'erreur d'InDesign pour ajuster le programme |
| Images manquantes dans InDesign | Dossier `_Links` déplacé | Le remettre à côté du `.idml`, ou **Fenêtre > Liens** |

**Diagnostic avancé** : pour afficher les blocs de texte bruts lus dans le PDF (position, taille, contenu) :

```
java -Ddbg=1 Pdf2Idml.java mon_fichier.pdf
```
